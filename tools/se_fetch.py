#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 20 results/2026-10-27-asr-confidence.md: шумодавы для замера — скачать в models/se-try/<имя>/ (внутри проекта)
и сверить. Список и размеры — до скачивания, с разрешения владельца 13.11 («Всё, ≈1,1 ГБ»).

Сверка: у файлов Hugging Face — sha256 из LFS; у релизов GitHub — digest из API, если он есть, иначе размер; у файлов
из репозитория GitHub — git-хэш блоба из API; у ModelScope — sha256 из API; у dl.fbaipublicfiles.com — начало sha256 в
имени файла. Уже скачанное и сверенное не качается заново.

    python3 -I tools/se_fetch.py [имя …]          # без имён — всё
"""
import hashlib
import json
import os
import subprocess
import sys
import urllib.request

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAIN = os.path.dirname(os.path.dirname(R)) if os.path.basename(os.path.dirname(R)) == '.worktrees' else R
OUT = os.path.join(MAIN, 'models', 'se-try')
UA = {'User-Agent': 'falar-research/1.0'}
GH = 'https://github.com'
HF = 'https://huggingface.co'

# имя → [(url, файл, как сверять)]; как сверять: ('hf', repo, путь) | ('ghrel', repo, тег, файл) | ('ghblob', repo,
# ветка, путь) | ('ms', repo, путь) | ('fb', префикс sha256)
LIST = {
    'dpdfnet': [(f'{GH}/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/{f}', f,
                 ('ghrel', 'k2-fsa/sherpa-onnx', 'speech-enhancement-models', f))
                for f in ('dpdfnet_baseline.onnx', 'dpdfnet4.onnx', 'dpdfnet8.onnx')],
    'ulunas': [(f'https://raw.githubusercontent.com/Xiaobin-Rong/ul-unas/main/ulunas_onnx/onnx_models/{f}', f,
                ('ghblob', 'Xiaobin-Rong/ul-unas', 'main', f'ulunas_onnx/onnx_models/{f}'))
               for f in ('ulunas_stream_simple.onnx',)],
    'fastenhancer': [(f'{GH}/aask1357/fastenhancer/releases/download/onnx-dns-v1.0.0/{f}', f,
                      ('ghrel', 'aask1357/fastenhancer', 'onnx-dns-v1.0.0', f)) for f in ('fastenhancer_l.onnx',)],
    'nsnet2': [('https://raw.githubusercontent.com/microsoft/DNS-Challenge/icassp2021-final/NSNet2-baseline/'
                'nsnet2-20ms-baseline.onnx', 'nsnet2-20ms-baseline.onnx',
                ('ghblob', 'microsoft/DNS-Challenge', 'icassp2021-final', 'NSNet2-baseline/nsnet2-20ms-baseline.onnx'))],
    'dtln': [(f'https://raw.githubusercontent.com/breizhn/DTLN/master/pretrained_model/{f}', f,
              ('ghblob', 'breizhn/DTLN', 'master', f'pretrained_model/{f}')) for f in ('model_1.onnx', 'model_2.onnx')],
    'zipenhancer': [('https://www.modelscope.cn/api/v1/models/iic/speech_zipenhancer_ans_multiloss_16k_base/repo?'
                     'Revision=master&FilePath=onnx_model.onnx', 'onnx_model.onnx',
                     ('ms', 'iic/speech_zipenhancer_ans_multiloss_16k_base', 'onnx_model.onnx'))],
    'deepfilternet3': [(f'{GH}/Rikorose/DeepFilterNet/releases/download/v0.5.6/deep-filter-0.5.6-x86_64-unknown-linux-musl',
                        'deep-filter', ('ghrel', 'Rikorose/DeepFilterNet', 'v0.5.6',
                                        'deep-filter-0.5.6-x86_64-unknown-linux-musl'))],
    'rnnoise': [(f'{GH}/xiph/rnnoise/releases/download/v0.2/rnnoise-0.2.tar.gz', 'rnnoise-0.2.tar.gz',
                 ('ghrel', 'xiph/rnnoise', 'v0.2', 'rnnoise-0.2.tar.gz'))],
    'voxlock': [(f'{HF}/arbazsiddiqui/voxlock/resolve/main/onnx/v2/{f}', f, ('hf', 'arbazsiddiqui/voxlock', f'onnx/v2/{f}'))
                for f in ('enroll.onnx', 'chunk.onnx', 'chunk_int8.onnx')],
    'frcrn': [(f'{HF}/alibabasglab/FRCRN_SE_16K/resolve/main/last_best_checkpoint.pt', 'last_best_checkpoint.pt',
               ('hf', 'alibabasglab/FRCRN_SE_16K', 'last_best_checkpoint.pt'))],
    'mossformergan': [(f'{HF}/alibabasglab/MossFormerGAN_SE_16K/resolve/main/last_best_checkpoint.pt',
                       'last_best_checkpoint.pt', ('hf', 'alibabasglab/MossFormerGAN_SE_16K', 'last_best_checkpoint.pt'))],
    'mossformer2': [(f'{HF}/alibabasglab/MossFormer2_SE_48K/resolve/main/last_best_checkpoint.pt',
                     'last_best_checkpoint.pt', ('hf', 'alibabasglab/MossFormer2_SE_48K', 'last_best_checkpoint.pt'))],
    'metadns64': [('https://dl.fbaipublicfiles.com/adiyoss/denoiser/dns64-a7761ff99a7d5bb6.th',
                   'dns64-a7761ff99a7d5bb6.th', ('fb', 'a7761ff99a7d5bb6'))],
    'htdemucs': [('https://dl.fbaipublicfiles.com/demucs/hybrid_transformer/955717e8-8726e21a.th',
                  '955717e8-8726e21a.th', ('fb', '8726e21a'))],
    'tiger': [(f'{HF}/JusperLee/TIGER-speech/resolve/main/{f}', f, ('hf', 'JusperLee/TIGER-speech', f))
              for f in ('model.safetensors', 'config.json')],
    'sepformer': [(f'{HF}/speechbrain/sepformer-dns4-16k-enhancement/resolve/main/{f}', f,
                   ('hf', 'speechbrain/sepformer-dns4-16k-enhancement', f))
                  for f in ('hyperparams.yaml', 'masknet.ckpt', 'encoder.ckpt', 'decoder.ckpt')],
    'metricganplus': [(f'{HF}/speechbrain/metricgan-plus-voicebank/resolve/main/{f}', f,
                       ('hf', 'speechbrain/metricgan-plus-voicebank', f)) for f in ('hyperparams.yaml', 'enhance_model.ckpt')],
}


def api(url):
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60) as r:
        return json.load(r)


def sha256(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()


def git_blob(path):
    n = os.path.getsize(path)
    h = hashlib.sha1(f'blob {n}\0'.encode())
    with open(path, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()


_cache = {}


def expected(how):
    """(вид, значение): ('sha256', …) | ('git', …) | ('size', n) | ('prefix', …)."""
    kind = how[0]
    if kind == 'hf':
        _, repo, path = how
        key = ('hf', repo)
        if key not in _cache:
            _cache[key] = {f['path']: f for f in api(f'{HF}/api/models/{repo}/tree/main?recursive=1') if f['type'] == 'file'}
        f = _cache[key][path]
        return ('sha256', f['lfs']['oid']) if f.get('lfs') else ('git', f['oid'])
    if kind == 'ghrel':
        _, repo, tag, name = how
        key = ('ghrel', repo, tag)
        if key not in _cache:
            _cache[key] = {a['name']: a for a in api(f'https://api.github.com/repos/{repo}/releases/tags/{tag}')['assets']}
        a = _cache[key][name]
        d = a.get('digest') or ''
        return ('sha256', d.split(':', 1)[1]) if d.startswith('sha256:') else ('size', a['size'])
    if kind == 'ghblob':
        _, repo, ref, path = how
        d = api(f'https://api.github.com/repos/{repo}/contents/{path}?ref={ref}')
        return ('git', d['sha'])
    if kind == 'ms':
        _, repo, path = how
        key = ('ms', repo)
        if key not in _cache:
            _cache[key] = {f['Path']: f for f in api(f'https://modelscope.cn/api/v1/models/{repo}/repo/files?Recursive=true')
                           ['Data']['Files']}
        f = _cache[key][path]
        return ('sha256', f['Sha256']) if f.get('Sha256') else ('size', f['Size'])
    if kind == 'fb':
        return ('prefix', how[1])
    raise ValueError(kind)


def check(path, exp, name):
    kind, v = exp
    if kind == 'sha256':
        return sha256(path) == v
    if kind == 'git':
        return git_blob(path) == v
    if kind == 'size':
        return os.path.getsize(path) == v
    if kind == 'prefix':
        return sha256(path).startswith(v)
    return False


def main():
    want = sys.argv[1:] or list(LIST)
    bad = []
    for name in want:
        d = os.path.join(OUT, name)
        os.makedirs(d, exist_ok=True)
        for url, fn, how in LIST[name]:
            path = os.path.join(d, fn)
            exp = expected(how)
            if os.path.exists(path) and check(path, exp, fn):
                print(f'{name}/{fn}: уже есть, сверено ({exp[0]})', flush=True)
                continue
            tmp = path + '.part'
            r = subprocess.run(['curl', '-sSL', '--fail', '--retry', '3', '--connect-timeout', '30', '--speed-limit', '20000',
                                '--speed-time', '60', '-A', UA['User-Agent'], '-o', tmp, url])
            if r.returncode != 0 or not os.path.exists(tmp):
                bad.append(f'{name}/{fn}: не скачался'); print(bad[-1], flush=True); continue
            os.replace(tmp, path)
            ok = check(path, exp, fn)
            print(f'{name}/{fn}: {os.path.getsize(path) / 1e6:.2f} МБ, сверка {exp[0]} — {"да" if ok else "НЕТ"}', flush=True)
            if not ok:
                bad.append(f'{name}/{fn}: сверка не сошлась')
    print('итог: всё сверено' if not bad else 'итог: ' + '; '.join(bad), flush=True)
    sys.exit(1 if bad else 0)


if __name__ == '__main__':
    main()
