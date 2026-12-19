#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 20: шумодавы на PyTorch (видеокарта) — окружение ~/tools/venv-se. Вид тот же, что в se_zoo.py: звук 16 кГц →
звук 16 кГц той же длины. Модели — в models/se-try/<имя>/, код — пакеты авторов (clearvoice, denoiser, demucs,
speechbrain) и TIGER из его репозитория (models/se-try/tiger/code).
"""
import os
import sys

import numpy as np
import torch

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAIN = os.path.dirname(os.path.dirname(R)) if os.path.basename(os.path.dirname(R)) == '.worktrees' else R
SE = os.path.join(MAIN, 'models', 'se-try')
SR = 16000
DEV = torch.device('cuda')
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from se_zoo import _fit, _r16to, _rto16, _segmented  # noqa: E402


class ClearVoiceSE:
    """ClearerVoice-Studio (clearvoice 0.1.2): аргументы — из конфига пакета, декодирование — decode_one_audio пакета.
    FRCRN — с нормировкой уровня audio_norm и возвратом уровня, как в пакете (DataReader); MossFormer2 — 48 кГц.
    Где видеокарте 4 ГБ не хватает памяти на реплику целиком: MossFormerGAN — сегментное декодирование пакета окнами
    6 с вместо 10 с конфига (на 10 с не хватает памяти, 8 с — впритык: 3,0 ГБ); FRCRN — реплика длиннее 40 с делится
    окнами 40 с (se_zoo._segmented), каждое окно — тем же путём пакета, что реплика целиком (конфиг: целиком до 120 с;
    57 с целиком не помещается). Окно пакета FRCRN (1 с) не меняется: от него зависит, сколько нулей дописывается в
    конец перед моделью."""
    where = 'видеокарта, PyTorch (clearvoice)'
    NAMES = {'frcrn': 'FRCRN_SE_16K', 'mossformergan': 'MossFormerGAN_SE_16K', 'mossformer2': 'MossFormer2_SE_48K'}
    FIT = {'mossformergan': (6.0, 6.0)}                             # (целиком до, окно), с — сегменты пакета
    LIMIT = {'frcrn': 40 * SR}                                      # длиннее — окнами se_zoo._segmented

    def __init__(self, key):
        from clearvoice.network_wrapper import network_wrapper
        from clearvoice import networks
        self.name, net = key, self.NAMES[key]
        d = os.path.join(SE, key)
        best = os.path.join(d, 'last_best_checkpoint')
        if not os.path.exists(best):                       # как файл в репозитории HF: имя файла весов
            open(best, 'w').write('last_best_checkpoint.pt\n')
        w = network_wrapper()
        w.model_name = net
        w.load_args_se()
        a = w.args
        a.task, a.network, a.checkpoint_dir = 'speech_enhancement', net, d
        if key in self.FIT:
            a.one_time_decode_length, a.decode_window = self.FIT[key]
        self.args = a
        self.net = getattr(networks, f'CLS_{net}')(a)
        self.sr = a.sampling_rate

    def __call__(self, x):
        from clearvoice.dataloader.dataloader import audio_norm
        z = _r16to(x, self.sr).astype(np.float64)
        scalar = 1.0
        if self.args.network == 'FRCRN_SE_16K':
            z, scalar = audio_norm(z)
        z = np.asarray(z, np.float32)
        lim = self.LIMIT.get(self.name)
        y = _segmented(self._dec, z, lim, lim) if lim else self._dec(z)
        return _rto16(np.asarray(y, np.float32) * scalar, self.sr, len(x))

    def _dec(self, z):
        from clearvoice.utils.decode import decode_one_audio
        with torch.no_grad():
            y = decode_one_audio(self.net.model, self.net.device, z.reshape(1, -1).astype(np.float32), self.args)
        return np.asarray(y, np.float32).reshape(-1)[:len(z)]


class MetaDenoiser:
    """Meta Denoiser dns64 (facebookresearch/denoiser, pretrained.dns64): Demucs(hidden=64), 16 кГц, без сухой примеси."""
    name, where = 'metadns64', 'видеокарта, PyTorch (denoiser)'

    def __init__(self):
        from denoiser.demucs import Demucs
        self.m = Demucs(hidden=64, sample_rate=16_000)
        st = torch.load(os.path.join(SE, 'metadns64', 'dns64-a7761ff99a7d5bb6.th'), map_location='cpu', weights_only=True)
        self.m.load_state_dict(st)
        self.m.to(DEV).eval()

    def __call__(self, x):
        with torch.no_grad():
            y = self.m(torch.from_numpy(x)[None, None].to(DEV))[0, 0].cpu().numpy()
        return _fit(y, len(x))


class HtDemucs:
    """HTDemucs (facebookresearch/demucs, htdemucs 955717e8): 44,1 кГц стерео, дорожка «vocals» — голос без музыки.
    Файл — пакет demucs с классом модели внутри: грузится с weights_only=False (сверен по sha256 из имени файла)."""
    name, where = 'htdemucs', 'видеокарта, PyTorch (demucs)'

    def __init__(self):
        from demucs.states import load_model
        pkg = torch.load(os.path.join(SE, 'htdemucs', '955717e8-8726e21a.th'), map_location='cpu', weights_only=False)
        self.m = load_model(pkg)
        self.m.to(DEV).eval()
        self.vi = self.m.sources.index('vocals')

    def __call__(self, x):
        from demucs.apply import apply_model
        from scipy.signal import resample_poly
        z = resample_poly(x, 441, 160).astype(np.float32)
        mix = torch.from_numpy(np.stack([z, z]))[None].to(DEV)
        with torch.no_grad():
            out = apply_model(self.m, mix, device=DEV, split=True, overlap=0.25, progress=False)[0, self.vi]
        v = out.mean(0).cpu().numpy()
        return _fit(resample_poly(v, 160, 441).astype(np.float32), len(x))


class Tiger:
    """TIGER-speech (JusperLee/TIGER, inference_speech.py): разделение на два голоса, 16 кГц; берётся более громкий.
    Реплика длиннее 20 с — окнами 20 с (se_zoo._segmented, выбор голоса — в каждом окне): 29 с целиком не помещается
    в 4 ГБ."""
    name, where = 'tiger', 'видеокарта, PyTorch (TIGER)'
    LIMIT = 20 * SR

    def __init__(self):
        import json
        from safetensors.torch import load_file
        sys.path.insert(0, os.path.join(SE, 'tiger', 'code'))
        import look2hear.models
        cfg = json.load(open(os.path.join(SE, 'tiger', 'config.json')))
        self.m = look2hear.models.TIGER(**cfg)
        self.m.load_state_dict(load_file(os.path.join(SE, 'tiger', 'model.safetensors')))
        self.m.to(DEV).eval()

    def __call__(self, x):
        return _segmented(self._one, x, self.LIMIT, self.LIMIT)

    def _one(self, x):
        with torch.no_grad():
            est = self.m(torch.from_numpy(np.ascontiguousarray(x))[None, None].to(DEV))[0].cpu().numpy()     # [2, T]
        k = int(np.argmax((est.astype(np.float64) ** 2).mean(1)))
        return _fit(est[k], len(x))


class SpeechBrainSE:
    """SpeechBrain: SepFormer DNS4 (sepformer-dns4-16k-enhancement, SepformerSeparation) и MetricGAN+
    (metricgan-plus-voicebank, SpectralMaskEnhancement, вызов как в карточке модели: lengths=[1.0]); файлы — из
    models/se-try, без сети. SepFormer обучен на SI-SNR: масштаб и знак выхода произвольны (на чистой фразе выход
    в −0,0036 раза — громче на 49 дБ и перевёрнут), поэтому выход приводится к входу проекцией (наименьшие квадраты);
    реплика длиннее 10 с — окнами 10 с (se_zoo._segmented, проекция — в каждом окне): память растёт быстрее длины
    (10 с — 1,3 ГБ, 20 с — не помещается в 4 ГБ)."""
    LIMIT = 10 * SR
    where = 'видеокарта, PyTorch (speechbrain)'

    def __init__(self, key):
        self.name = key
        d = os.path.join(SE, key)
        opts = {'device': 'cuda:0'}
        if key == 'sepformer':
            from speechbrain.inference.separation import SepformerSeparation
            self.m = SepformerSeparation.from_hparams(source=d, savedir=d, run_opts=opts)
        else:
            from speechbrain.inference.enhancement import SpectralMaskEnhancement
            self.m = SpectralMaskEnhancement.from_hparams(source=d, savedir=d, run_opts=opts)

    def __call__(self, x):
        return _segmented(self._one, x, self.LIMIT, self.LIMIT) if self.name == 'sepformer' else self._one(x)

    def _one(self, x):
        t = torch.from_numpy(np.ascontiguousarray(x))[None].to(DEV)
        with torch.no_grad():
            if self.name == 'sepformer':
                y = self.m.separate_batch(t)[0, :, 0]
            else:
                y = self.m.enhance_batch(t, lengths=torch.tensor([1.0], device=DEV))[0]
        y = _fit(y.cpu().numpy(), len(x))
        if self.name == 'sepformer':
            yy = float(np.dot(y.astype(np.float64), y))
            y = (y * (float(np.dot(x.astype(np.float64), y)) / yy) if yy > 0 else y).astype(np.float32)
        return y


MODELS = {
    'frcrn': lambda: ClearVoiceSE('frcrn'), 'mossformergan': lambda: ClearVoiceSE('mossformergan'),
    'mossformer2': lambda: ClearVoiceSE('mossformer2'), 'metadns64': MetaDenoiser, 'htdemucs': HtDemucs, 'tiger': Tiger,
    'sepformer': lambda: SpeechBrainSE('sepformer'), 'metricganplus': lambda: SpeechBrainSE('metricganplus'),
}


def load(name):
    return MODELS[name]()
