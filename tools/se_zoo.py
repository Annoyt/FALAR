#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 20 results/2026-10-27-asr-confidence.md: шумодавы для замера — единый вид «звук 16 кГц → звук 16 кГц той же длины».

Модели — в models/se-try/<имя>/ (tools/se_fetch.py). Каждая обёртка повторяет пример авторов (ссылка — у обёртки):
окно, сдвиг, нормировки, задержку. Потоковые — кадр за кадром с начала куска, в конце — хвост тишины длиной в задержку
модели, задержка снимается: выход той же длины и по времени совпадает со входом. Пик выше 1 приводится к 0,99 (общее
правило шага 20, не здесь — в tools/se_eval.py).

Окружения:
  - ONNX — ~/tools/venv-comet-gpu + onnxruntime-gpu из ~/tools/ort-gpu-pkg (CUDA — где модель целиком, потоковые
    кадр за кадром — на процессоре, как на телефоне);
  - gtcrn — .venv проекта (sherpa-onnx, тот же путь, что у шумодава нарезки в приложении);
  - PyTorch — ~/tools/venv-se (torch из venv-comet-gpu, пакеты clearvoice, denoiser, demucs, speechbrain без
    зависимостей).
"""
import os
import subprocess
import sys
import tempfile

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAIN = os.path.dirname(os.path.dirname(R)) if os.path.basename(os.path.dirname(R)) == '.worktrees' else R
SE = os.path.join(MAIN, 'models', 'se-try')
SR = 16000


def _ort(path, gpu, threads=1):
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    so.inter_op_num_threads = 1
    prov = ['CUDAExecutionProvider', 'CPUExecutionProvider'] if gpu else ['CPUExecutionProvider']
    s = ort.InferenceSession(path, so, providers=prov)
    if gpu and s.get_providers()[0] != 'CUDAExecutionProvider':
        raise RuntimeError(f'{path}: нет CUDA — см. начало файла')
    return s


class _GraphStep:
    """Шаг потоковой ONNX-модели на видеокарте без пересылок: onnxruntime с CUDA Graph (граф записывается на первых
    вызовах, дальше только повторяется), вход и выход — постоянные буферы torch на видеокарте, состояние (входы 1… ↔
    выходы 1… по порядку) не уходит с видеокарты. Те же ядра, что у обычного вызова onnxruntime на видеокарте: кадр за
    кадром обычный вызов стоит ~5 мс на запуск ~600 мелких операций, повтор графа — доли миллисекунды."""

    def __init__(self, path, graph=True):
        import onnxruntime as ort
        import torch
        self.torch = torch
        so = ort.SessionOptions()
        so.log_severity_level = 3
        so.intra_op_num_threads = 1
        so.inter_op_num_threads = 1
        self.s = ort.InferenceSession(path, so, providers=[('CUDAExecutionProvider', {'enable_cuda_graph': '1'} if graph else {})])
        if self.s.get_providers()[0] != 'CUDAExecutionProvider':
            raise RuntimeError(f'{path}: нет CUDA — см. начало файла')
        ins, outs = self.s.get_inputs(), self.s.get_outputs()
        dev = torch.device('cuda')
        self.x = torch.zeros(ins[0].shape, dtype=torch.float32, device=dev)
        self.y = torch.zeros(outs[0].shape, dtype=torch.float32, device=dev)
        self.sizes = [int(np.prod(i.shape)) for i in ins[1:]]
        assert self.sizes == [int(np.prod(o.shape)) for o in outs[1:]], 'состояния входа и выхода не совпадают'
        self.offs, o = [], 0
        for n in self.sizes:
            self.offs.append(o)
            o += -(-n // 64) * 64                                  # каждое состояние — с границы 256 байт
        self.st_in = torch.zeros(o, dtype=torch.float32, device=dev)
        self.st_out = torch.zeros(o, dtype=torch.float32, device=dev)
        b = self.s.io_binding()
        b.bind_input(ins[0].name, 'cuda', 0, np.float32, list(ins[0].shape), self.x.data_ptr())
        b.bind_output(outs[0].name, 'cuda', 0, np.float32, list(outs[0].shape), self.y.data_ptr())
        for i, oo, off in zip(ins[1:], outs[1:], self.offs):
            b.bind_input(i.name, 'cuda', 0, np.float32, list(i.shape), self.st_in.data_ptr() + 4 * off)
            b.bind_output(oo.name, 'cuda', 0, np.float32, list(oo.shape), self.st_out.data_ptr() + 4 * off)
        self.b = b

    def reset(self, states):
        """Начальные состояния — массивы numpy для входов 1… по порядку."""
        self.st_in.zero_()
        for v, off, n in zip(states, self.offs, self.sizes):
            self.st_in[off:off + n] = self.torch.from_numpy(np.ascontiguousarray(v, np.float32).reshape(-1)).cuda()

    def step(self, frame):
        """frame — тензор torch на видеокарте (форма входа 0); выход — общий буфер, следующий шаг его перепишет."""
        self.x.copy_(frame.reshape(self.x.shape))
        self.torch.cuda.synchronize()
        self.s.run_with_iobinding(self.b)
        self.b.synchronize_outputs()
        self.st_in.copy_(self.st_out)
        return self.y


def _segmented(fn, x, limit, win):
    """Кусок длиннее limit отсчётов — окнами win, как сегментное декодирование clearvoice и modelscope: шаг 0,75·win,
    у внутренних стыков отбрасывается по (win − шаг)/2, последнее окно — до конца куска. Не длиннее limit — целиком.
    Нужно моделям, которым на видеокарте 4 ГБ не хватает памяти на длинную реплику целиком."""
    n = len(x)
    if n <= limit:
        return fn(x)
    step = int(win * 0.75)
    g = (win - step) // 2
    out = np.zeros(n, np.float32)
    cur = 0
    while True:
        end = min(cur + win, n)
        y = np.asarray(fn(x[cur:end]), np.float32)
        a, b = (0 if cur == 0 else g), (end - cur if end == n else win - g)
        out[cur + a:cur + b] = y[a:b]
        if end == n:
            return out
        cur += step


def _r16to(x, sr):
    from scipy.signal import resample_poly
    return x if sr == SR else resample_poly(x, sr // 1000, 16).astype(np.float32)


def _rto16(y, sr, n):
    from scipy.signal import resample_poly
    y = y if sr == SR else resample_poly(y, 16, sr // 1000).astype(np.float32)
    return _fit(y, n)


def _fit(y, n):
    y = np.asarray(y, np.float32).reshape(-1)
    return y[:n] if len(y) >= n else np.concatenate([y, np.zeros(n - len(y), np.float32)])


# ---- лёгкие потоковые ---------------------------------------------------------------------------------------------

class Gtcrn:
    """GTCRN тем же путём, что шумодав нарезки приложения: sherpa-onnx OfflineSpeechDenoiser (окно корень из Ханна,
    512/256). Хвост 512 нулей — чтобы последний кадр не потерялся."""
    name, where = 'gtcrn', 'процессор, sherpa-onnx'

    def __init__(self):
        import sherpa_onnx
        cfg = sherpa_onnx.OfflineSpeechDenoiserConfig(model=sherpa_onnx.OfflineSpeechDenoiserModelConfig(
            gtcrn=sherpa_onnx.OfflineSpeechDenoiserGtcrnModelConfig(model=os.path.join(MAIN, 'models', 'denoiser',
                                                                                         'gtcrn_simple.onnx')),
            num_threads=1))
        self.d = sherpa_onnx.OfflineSpeechDenoiser(cfg)

    def __call__(self, x):
        y = self.d(np.concatenate([x, np.zeros(512, np.float32)]), SR).samples
        return _fit(np.array(y, np.float32), len(x))


class StftStream:
    """Модели вида GTCRN / UL-UNAS в ONNX: кадр [1, 257, 1, 2] и кэши, STFT torch (center, отражение). UL-UNAS — окно
    Ханна (ulunas_onnx/README.md); выход — torch.istft той же длины."""

    def __init__(self, path, window='hann'):
        import torch
        self.torch = torch
        self.s = _ort(path, gpu=False)
        self.cache = {i.name: np.zeros(i.shape, np.float32) for i in self.s.get_inputs()[1:]}
        self.win = torch.hann_window(512) if window == 'hann' else torch.hann_window(512).sqrt()

    def __call__(self, x):
        torch = self.torch
        spec = torch.view_as_real(torch.stft(torch.from_numpy(x)[None], 512, 256, 512, self.win, return_complex=True)).numpy()
        cache = {k: v.copy() for k, v in self.cache.items()}
        names = [o.name for o in self.s.get_outputs()]
        out = np.empty_like(spec)
        for t in range(spec.shape[2]):
            r = self.s.run(None, {'mix': spec[:, :, t:t + 1, :], **cache})
            out[:, :, t:t + 1, :] = r[0]
            cache = {k: v for k, v in zip(cache, r[1:])}
        c = torch.complex(torch.from_numpy(out[..., 0]), torch.from_numpy(out[..., 1]))
        return torch.istft(c, 512, 256, 512, self.win, length=len(x))[0].numpy().astype(np.float32)


class Ulunas(StftStream):
    name, where = 'ulunas', 'процессор, onnxruntime'

    def __init__(self):
        super().__init__(os.path.join(SE, 'ulunas', 'ulunas_stream_simple.onnx'), 'hann')


class FastEnhancer:
    """FastEnhancer-L, звук в звук (aask1357.github.io/fastenhancer/onnx): кусок 100 отсчётов на вызов, задержка n − h =
    412 отсчётов (длина входного кэша). На процессоре: у DFT и SplitToSequence нет ядер CUDA, CUDA Graph невозможен."""
    name, where = 'fastenhancer', 'процессор, onnxruntime'
    HOP = 100

    def __init__(self):
        self.s = _ort(os.path.join(SE, 'fastenhancer', 'fastenhancer_l.onnx'), gpu=False)
        ins = self.s.get_inputs()
        self.cache = {i.name: np.zeros(i.shape, np.float32) for i in ins[1:]}
        self.delay = ins[1].shape[1]

    def __call__(self, x):
        n = len(x)
        tot = -(-(n + self.delay) // self.HOP) * self.HOP
        xx = np.concatenate([x, np.zeros(tot - n, np.float32)])
        cache = {k: v.copy() for k, v in self.cache.items()}
        out = []
        for i in range(0, tot, self.HOP):
            r = self.s.run(None, {'wav_in': xx[None, i:i + self.HOP], **cache})
            out.append(r[0][0])
            cache = {k: v for k, v in zip(cache, r[1:])}
        return _fit(np.concatenate(out)[self.delay:], n)


class Dtln:
    """DTLN (breizhn/DTLN, real_time_processing_onnx.py): блок 512, сдвиг 128, два шага; задержка 384 отсчёта."""
    name, where = 'dtln', 'процессор, onnxruntime'
    BLOCK, SHIFT = 512, 128

    def __init__(self):
        self.s1 = _ort(os.path.join(SE, 'dtln', 'model_1.onnx'), gpu=False)
        self.s2 = _ort(os.path.join(SE, 'dtln', 'model_2.onnx'), gpu=False)
        self.n1 = [i.name for i in self.s1.get_inputs()]
        self.n2 = [i.name for i in self.s2.get_inputs()]

    def __call__(self, x):
        n, d = len(x), self.BLOCK - self.SHIFT
        xx = np.concatenate([x, np.zeros(d + self.SHIFT, np.float32)])
        st1 = np.zeros(self.s1.get_inputs()[1].shape, np.float32)
        st2 = np.zeros(self.s2.get_inputs()[1].shape, np.float32)
        inb = np.zeros(self.BLOCK, np.float32); outb = np.zeros(self.BLOCK, np.float32)
        nb = (len(xx) - d) // self.SHIFT
        y = np.zeros(nb * self.SHIFT, np.float32)
        for i in range(nb):
            inb[:-self.SHIFT] = inb[self.SHIFT:]
            inb[-self.SHIFT:] = xx[i * self.SHIFT:(i + 1) * self.SHIFT]
            f = np.fft.rfft(inb)
            mag, ph = np.abs(f), np.angle(f)
            m, st1 = self.s1.run(None, {self.n1[0]: mag.reshape(1, 1, -1).astype(np.float32), self.n1[1]: st1})
            blk = np.fft.irfft(mag * m.reshape(-1) * np.exp(1j * ph)).astype(np.float32)
            o, st2 = self.s2.run(None, {self.n2[0]: blk.reshape(1, 1, -1), self.n2[1]: st2})
            outb[:-self.SHIFT] = outb[self.SHIFT:]
            outb[-self.SHIFT:] = 0
            outb += o.reshape(-1)
            y[i * self.SHIFT:(i + 1) * self.SHIFT] = outb[:self.SHIFT]
        return _fit(y[d:], n)


class NsNet2:
    """NSNet2 (microsoft/DNS-Challenge, icassp2021-final, NSNet2-baseline): окно 20 мс корень из Ханна, сдвиг 10 мс,
    признак — log10 мощности, маска ограничена снизу −80 дБ; STFT и ISTFT — как в featurelib.py (без задержки)."""
    name, where = 'nsnet2', 'видеокарта, onnxruntime'
    NW, NH = 320, 160

    def __init__(self, gpu=True):
        self.s = _ort(os.path.join(SE, 'nsnet2', 'nsnet2-20ms-baseline.onnx'), gpu=gpu)
        self.win = np.sqrt(np.hanning(self.NW))

    def __call__(self, x):
        n, N, H, w = len(x), self.NW, self.NH, self.win
        nf = int(np.ceil((n + N - H) / H))
        xx = np.concatenate([x.astype(np.float64), np.zeros(nf * H - n)])
        fr = np.zeros(N); spec = np.zeros((N // 2 + 1, nf), complex)
        for k in range(nf):                                           # featurelib.stft
            fr = np.concatenate([fr[H:], xx[k * H:(k + 1) * H]])
            spec[:, k] = np.fft.rfft(w * fr, N)
        spec = spec[:, N // H - 1:]                                   # nodelay
        feat = np.log10(np.maximum(np.abs(spec) ** 2, 1e-12)).T[None].astype(np.float32)
        g = np.clip(self.s.run(None, {self.s.get_inputs()[0].name: feat})[0][0].T, 10 ** (-80 / 20), 1.0)
        out = spec * g
        T = out.shape[1]                                              # featurelib.istft
        y = np.zeros(H * (T - 1) + N)
        for k in range(T):
            y[k * H:k * H + N] += w * np.fft.irfft(out[:, k], N)[:N]
        return _fit(y.astype(np.float32), n)


class DpdfNet:
    """DPDFNet (sherpa-onnx offline-speech-denoiser-dpdfnet-impl.h): STFT 320/160, окно Ворбиса, center с отражением,
    кадр за кадром с состоянием (начало — erb_norm_init, spec_norm_init), сдвиг выхода на 2 окна (640 отсчётов).
    Кадр за кадром на видеокарте через _GraphStep (CUDA Graph): выход тот же до бита, что у обычного вызова, а быстрее в
    3,2–3,4 раза (RTF dpdfnet2 0,54 → 0,16, dpdfnet8 1,25 → 0,39); на процессоре — RTF около 0,6 (шаг 14)."""
    where = 'видеокарта, onnxruntime (CUDA Graph)'

    def __init__(self, variant, gpu=True, graph=True):
        import torch
        self.torch, self.name = torch, 'dpdfnet' + variant.strip('_')
        f = 'dpdfnet2.onnx' if variant == '2' else f'dpdfnet{variant}.onnx'
        path = os.path.join(MAIN, 'models', 'dpdfnet', f) if variant == '2' else os.path.join(SE, 'dpdfnet', f)
        self.g = _GraphStep(path) if gpu and graph else None
        self.s = self.g.s if self.g else _ort(path, gpu=gpu)
        m = self.s.get_modelmeta().custom_metadata_map
        self.nfft, self.hop, self.wl = int(m['n_fft']), int(m['hop_length']), int(m['window_length'])
        st = np.zeros(int(m['state_size']), np.float32)
        erb = np.array([float(v) for v in m['erb_norm_init'].split(',')], np.float32)
        spec = np.array([float(v) for v in m['spec_norm_init'].split(',')], np.float32)
        st[:len(erb)] = erb; st[int(m['erb_norm_state_size']):int(m['erb_norm_state_size']) + len(spec)] = spec
        self.state0 = st
        k = np.arange(self.wl)                                         # окно Ворбиса (sherpa MakeVorbisWindow)
        self.win = torch.from_numpy(np.sin(np.pi / 2 * np.sin(np.pi * (k + 0.5) / self.wl) ** 2).astype(np.float32))

    def __call__(self, x):
        torch, n, sh = self.torch, len(x), 2 * self.wl
        xx = torch.from_numpy(np.concatenate([x, np.zeros(sh, np.float32)]))[None]
        spec = torch.view_as_real(torch.stft(xx, self.nfft, self.hop, self.wl, self.win, center=True, pad_mode='reflect',
                                             return_complex=True))[0].numpy()          # [F, T, 2]
        if self.g:
            sg = torch.from_numpy(spec).permute(1, 0, 2).contiguous().cuda()             # [T, F, 2]
            og = torch.empty_like(sg)
            self.g.reset([self.state0])
            for t in range(sg.shape[0]):
                og[t] = self.g.step(sg[t])[0, 0]
            out = og.permute(1, 0, 2).cpu().numpy()
        else:
            st = self.state0.copy()
            out = np.empty_like(spec)
            for t in range(spec.shape[1]):
                e, st = self.s.run(None, {'spec': np.ascontiguousarray(spec[None, None, :, t, :]), 'state_in': st})
                out[:, t, :] = e[0, 0]
        c = torch.complex(torch.from_numpy(out[..., 0]), torch.from_numpy(out[..., 1]))[None]
        y = torch.istft(c, self.nfft, self.hop, self.wl, self.win, center=True, length=xx.shape[1])[0].numpy()
        return _fit(y[sh:], n)


class DeepFilterNet3:
    """DeepFilterNet3 — программа авторов (deep-filter 0.5.6, модель внутри), 48 кГц, -D — со снятой задержкой.
    Пачкой: все куски — файлами во временный каталог, один запуск программы."""
    name, where = 'deepfilternet3', 'процессор, программа авторов'
    batch = True

    def __call__(self, xs):
        import soundfile as sf
        exe = os.path.join(SE, 'deepfilternet3', 'deep-filter')
        with tempfile.TemporaryDirectory(dir=os.path.join(MAIN, '.stand')) as d:
            os.makedirs(os.path.join(d, 'in')); os.makedirs(os.path.join(d, 'out'))
            for k, x in enumerate(xs):
                sf.write(os.path.join(d, 'in', f'{k:06d}.wav'), _r16to(x, 48000), 48000, subtype='FLOAT')
            files = sorted(os.listdir(os.path.join(d, 'in')))
            for i in range(0, len(files), 200):
                subprocess.run([exe, '-D', '-o', os.path.join(d, 'out')] + [os.path.join(d, 'in', f) for f in files[i:i + 200]],
                               check=True, capture_output=True)
            return [_rto16(sf.read(os.path.join(d, 'out', f), dtype='float32')[0], 48000, len(x)) for f, x in zip(files, xs)]


class RnNoise:
    """RNNoise 0.2 (xiph): своя сборка из исходников релиза, examples/rnnoise_demo — сырой 16-битный звук 48 кГц,
    кадр 10 мс. Задержка — один кадр (480 отсчётов 48 кГц), снимается."""
    name, where = 'rnnoise', 'процессор, сборка исходников'
    batch = True

    def __init__(self):
        self.exe = os.path.join(SE, 'rnnoise', 'build', 'examples', 'rnnoise_demo')
        if not os.path.exists(self.exe):
            raise RuntimeError('RNNoise не собран: tools/se_eval.py build-rnnoise')

    def __call__(self, xs):
        out = []
        for x in xs:
            z = _r16to(x, 48000)
            pcm = (np.clip(np.concatenate([z, np.zeros(960, np.float32)]), -1, 1) * 32767).astype('<i2').tobytes()
            with tempfile.NamedTemporaryFile(dir=os.path.join(MAIN, '.stand')) as fi, \
                    tempfile.NamedTemporaryFile(dir=os.path.join(MAIN, '.stand')) as fo:
                fi.write(pcm); fi.flush()
                subprocess.run([self.exe, fi.name, fo.name], check=True, capture_output=True)
                y = np.frombuffer(open(fo.name, 'rb').read(), '<i2').astype(np.float32) / 32768
            out.append(_rto16(y[480:], 48000, len(x)))
        return out


# ---- тяжёлые целиком ----------------------------------------------------------------------------------------------

class ZipEnhancer:
    """ZipEnhancer (modelscope iic/speech_zipenhancer_ans_multiloss_16k_base, README «调用提供的onnx模型»): audio_norm
    на всю реплику, в каждом вызове — нормировка к единичному RMS, STFT 400/100 Ханн, center, сжатие модуля ^0,3;
    уровень входа возвращается. Реплика до 2 с — дополняется нулями до 2 с, как в ANSZipEnhancerPipeline; длиннее —
    окна 2 с с шагом 1,5 с (у стыков по 0,25 с отбрасывается), как пайплайн режет реплики длиннее 6 с; последнее окно у
    пайплайна оставляет нулями последние 0,25 с — здесь оно пишется до конца. Целиком 2–6 с, как у пайплайна, в 4 ГБ
    не помещается: внимание по времени растёт как квадрат длины — 4 с просят буфер 1,3 ГБ, 6 с — 3,0 ГБ (onnxruntime,
    14.11); помещается только до ~3 с. На процессоре проход 6 с исчерпал оперативную память ПК (15 ГБ)."""
    name, where = 'zipenhancer', 'видеокарта, onnxruntime'
    W, S = 32000, 24000

    def __init__(self, gpu=True):
        import onnxruntime as ort
        import torch
        self.torch = torch
        so = ort.SessionOptions()
        so.log_severity_level = 3
        so.intra_op_num_threads = 1
        so.inter_op_num_threads = 1
        prov = [('CUDAExecutionProvider', {'cudnn_conv_algo_search': 'HEURISTIC'})] if gpu else ['CPUExecutionProvider']
        self.s = ort.InferenceSession(os.path.join(SE, 'zipenhancer', 'onnx_model.onnx'), so, providers=prov)
        if gpu and self.s.get_providers()[0] != 'CUDAExecutionProvider':
            raise RuntimeError('ZipEnhancer: нет CUDA — см. начало файла')
        self.win = torch.hann_window(400)

    def __call__(self, x):
        n = len(x)
        xd = x.astype(np.float64)
        rms = (xd ** 2).mean() ** 0.5
        if rms < 1e-9:
            return x.copy()
        s1 = 10 ** (-25 / 20) / rms                                   # modelscope audio_norm
        p = (xd * s1) ** 2
        s2 = 10 ** (-25 / 20) / (p[p > p.mean()].mean() ** 0.5)
        a = (xd * s1 * s2).astype(np.float32)
        W, S = self.W, self.S
        if n <= W:
            y = self._one(np.concatenate([a, np.zeros(W - n, np.float32)]))[:n]
        else:
            T = n if (n - W) % S == 0 else ((n - W) // S + 1) * S + W
            aa = np.concatenate([a, np.zeros(T - n, np.float32)])
            y, g, cur = np.zeros(T, np.float32), (W - S) // 2, 0
            while cur + W <= T:
                o = self._one(aa[cur:cur + W])
                lo = 0 if cur == 0 else g
                hi = W if cur + W == T else W - g
                y[cur + lo:cur + hi] = o[lo:hi]
                cur += S
            y = y[:n]
        return _fit(y / (s1 * s2), n)

    def _one(self, a):
        torch = self.torch
        nf = float(np.sqrt(len(a) / max(np.sum(a.astype(np.float64) ** 2), 1e-12)))
        t = torch.from_numpy(a * nf)[None]
        st = torch.view_as_real(torch.stft(t, 400, 100, 400, self.win, center=True, pad_mode='reflect', return_complex=True))
        mag = torch.sqrt(st.pow(2).sum(-1) + 1e-9)
        pha = torch.atan2(st[..., 1], st[..., 0] + 1e-5)
        mag = mag.pow(0.3)
        amp, ph = self.s.run(None, {'noisy_mag': mag.numpy(), 'noisy_pha': pha.numpy()})
        amp = torch.from_numpy(amp).pow(1 / 0.3); ph = torch.from_numpy(ph)
        y = torch.istft(torch.complex(amp * torch.cos(ph), amp * torch.sin(ph)), 400, 100, 400, self.win, center=True,
                        length=len(a))[0].numpy()
        return _fit(y / nf, len(a))


class VoxLock:
    """VoxLock v2 (arbazsiddiqui/voxlock, voxlock/core.py, Apache-2.0): образец голоса — самые громкие 3 с в первых 15 с
    самой реплики; реплика короче 3 с остаётся как есть (так делает isolate() пакета). fp32 на видеокарте."""
    name, where = 'voxlock', 'видеокарта, onnxruntime'
    HOP, NFFT, PAD, SAMPLE, GAIN = 128, 512, 256, 3 * SR, -0.5

    def __init__(self, chunk='chunk.onnx', gpu=True):
        self.enroll = _ort(os.path.join(SE, 'voxlock', 'enroll.onnx'), gpu=gpu, threads=4)
        self.chunk = _ort(os.path.join(SE, 'voxlock', chunk), gpu=gpu, threads=4)
        self.state = tuple(dict((i.name, i.shape) for i in self.chunk.get_inputs())['h'])
        self.win2 = (0.5 - 0.5 * np.cos(2 * np.pi * np.arange(self.NFFT) / self.NFFT)).astype(np.float32) ** 2

    def loud(self, x, sec=3.0, within=15.0):
        seg = x[:int(within * SR)]
        n, w = len(seg) // 160, int(sec * SR / 160)
        if n <= w:
            return seg[:self.SAMPLE]
        e = (seg[:n * 160].reshape(n, 160) ** 2).mean(1)
        st = int(np.convolve(e, np.ones(w), 'valid').argmax()) * 160
        return seg[st:st + int(sec * SR)]

    def __call__(self, x):
        x = np.asarray(x, np.float32)
        if len(x) < self.SAMPLE:
            return x.copy()
        voice = dict(zip(('enroll_n', 'k', 'v'), self.enroll.run(None, {'enroll': self.loud(x)[None]})))
        h = np.zeros(self.state, np.float32); c = np.zeros_like(h)
        P, H, N = self.PAD, self.HOP, self.NFFT
        b = np.concatenate([x[1:P + 1][::-1], x, x[-P - 1:-1][::-1]])          # отражение по краям, как torch.stft
        nfr = 1 + (len(b) - N) // H
        b = np.pad(b, (0, max(0, (nfr - 1) * H + N - len(b))))
        ola = np.zeros((nfr - 1) * H + N, np.float32); env = np.zeros_like(ola)
        for s in range(0, nfr, 100):
            k = min(100, nfr - s)
            seg = b[s * H:s * H + (k - 1) * H + N]
            fr, h, c = self.chunk.run(None, {'wav': seg[None], **voice, 'h': h, 'c': c})
            for j in range(k):
                ola[(s + j) * H:(s + j) * H + N] += fr[0, j]; env[(s + j) * H:(s + j) * H + N] += self.win2
        y = ola / np.where(env > 1e-11, env, 1.0) * self.GAIN
        return _fit(y[P:P + len(x)], len(x))


MODELS = {
    'gtcrn': Gtcrn, 'ulunas': Ulunas, 'fastenhancer': FastEnhancer, 'dtln': Dtln, 'nsnet2': NsNet2,
    'dpdfnetbaseline': lambda: DpdfNet('_baseline'), 'dpdfnet2': lambda: DpdfNet('2'), 'dpdfnet4': lambda: DpdfNet('4'),
    'dpdfnet8': lambda: DpdfNet('8'), 'deepfilternet3': DeepFilterNet3, 'rnnoise': RnNoise,
    'zipenhancer': ZipEnhancer, 'voxlock': VoxLock,
}


def load(name):
    if name not in MODELS:
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        import se_zoo_torch
        return se_zoo_torch.load(name)
    return MODELS[name]()
