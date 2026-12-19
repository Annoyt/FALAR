#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 16г: сжатие только весов. Умножения (MatMul) с постоянными весами → MatMulNBits: 8 бит, блоки по 128 вдоль
входа, у каждого блока своя шкала и нуль (onnxruntime 1.31.1, MatMulNBitsQuantizer). Сигналы между слоями остаются
float32. Свёртки, LSTM и прочее не трогаются. Из fp32 в формате sherpa (tools/colab/parakeet_ft.py export с
export_fp32=True) — в папку, которую берёт tools/parakeet_ort.py (имена *.int8.onnx, как у приложения):
    ~/tools/venv-nemo/bin/python tools/asr_w8_quant.py .stand/parakeet-w8/work/export .stand/parakeet-w8/arm-w8
"""
import os
import shutil
import sys
import types

import onnx
from onnx import numpy_helper

if 'onnx_ir' not in sys.modules:
    # квантователю onnx_ir нужен только тут: веса в numpy и обратно в тензор ONNX — то же делает onnx.numpy_helper
    # (пакета onnx_ir в наших окружениях нет, а качать его ради двух вызовов незачем)
    class _Tensor:
        def __init__(self, arr, name=''):
            self.arr, self.name = arr, name
    _ir = types.ModuleType('onnx_ir')
    _ir.from_proto = lambda t: types.SimpleNamespace(numpy=lambda: numpy_helper.to_array(t))
    _ir.Tensor = _Tensor
    _ir.serde = types.SimpleNamespace(serialize_tensor=lambda t: numpy_helper.from_array(t.arr, t.name))
    sys.modules['onnx_ir'] = _ir

from onnxruntime.quantization.matmul_nbits_quantizer import MatMulNBitsQuantizer  # noqa: E402


def ops(model):
    out = {}
    for nd in model.graph.node:
        out[nd.op_type] = out.get(nd.op_type, 0) + 1
    return out


def main(src, dst, bits=8, block=128):
    os.makedirs(dst, exist_ok=True)
    for m in ('encoder', 'decoder', 'joiner'):
        model = onnx.load(os.path.join(src, f'{m}.onnx'))              # внешние веса подтягиваются сами
        meta = [(p.key, p.value) for p in model.metadata_props]
        before = ops(model)
        q = MatMulNBitsQuantizer(model, bits=bits, block_size=block, is_symmetric=False)
        q.process()
        out = q.model.model
        while len(out.metadata_props):                                 # метаданные sherpa — как были
            out.metadata_props.pop()
        for k, v in meta:
            p = out.metadata_props.add()
            p.key, p.value = k, v
        path = os.path.join(dst, f'{m}.int8.onnx')
        onnx.save(out, path)
        after = ops(out)
        print(f'{m}: MatMul {before.get("MatMul", 0)} → MatMulNBits {after.get("MatMulNBits", 0)}, MatMul осталось '
              f'{after.get("MatMul", 0)}; Conv {after.get("Conv", 0)} (float32); {os.path.getsize(path) / 2 ** 20:.0f} МБ; '
              f'метаданных {len(meta)}', flush=True)
    shutil.copy(os.path.join(src, 'tokens.txt'), dst)


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2])
