#!/usr/bin/env python3
"""Готовый граф QNN от AI Hub (precompiled_qnn_onnx, bench/npu/aihub_ctx.py) → файлы для приложения.

AI Hub отдаёт model.onnx (узел EPContext со ссылкой на контекст QNN) и model.bin (сам контекст, ~0,6 ГБ). Вход и выход —
по-разному: у v68 uint16 (сетка QDQ-модели приложения, вокруг EPContext — пары DequantizeLinear/QuantizeLinear), у v69
float прямо в EPContext (квантует сам граф QNN). А в Java ONNX Runtime 1.29 тензоров uint16 нет. Поэтому здесь вход и выход
снова float, как у npu/encoder-npu.onnx, которую приложение грузило раньше: на входе остаётся QuantizeLinear, на выходе —
DequantizeLinear (их ORT считает на процессоре, контекст — на NPU). Выходы — в порядке output_0 (признаки), output_1
(длина). Контекст переименовывается под поколение (qnn-v68.bin), ссылка в EPContext — тоже: телефон кладёт рядом файлы
только своего поколения.

  .stand/venv-qnn/bin/python -I bench/npu/qnn_ctx_float.py КАТАЛОГ_AIHUB ВЫХОД v68
     КАТАЛОГ_AIHUB — где model.onnx и model.bin (распакованный архив задания сборки)
"""
import os
import shutil
import sys

import onnx
from onnx import TensorProto, helper


def main():
    src, dst, gen = sys.argv[1:4]
    m = onnx.load(os.path.join(src, "model.onnx"), load_external_data=False)
    g = m.graph
    by_out = {o: n for n in g.node for o in n.output}
    users = {}
    for n in g.node:
        for i in n.input:
            users.setdefault(i, []).append(n)
    drop = []
    # вход: float → QuantizeLinear (DequantizeLinear перед ним — лишний)
    for inp in g.input:
        if inp.type.tensor_type.elem_type == TensorProto.FLOAT:   # v69: float сразу в EPContext — как есть
            continue
        dq = [n for n in users.get(inp.name, []) if n.op_type == "DequantizeLinear"]
        if len(dq) != 1:
            sys.exit(f"вход {inp.name}: ждал один DequantizeLinear, а их {len(dq)}")
        q = [n for n in users.get(dq[0].output[0], []) if n.op_type == "QuantizeLinear"]
        if len(q) != 1:
            sys.exit(f"вход {inp.name}: за DequantizeLinear ждал один QuantizeLinear")
        q[0].input[0] = inp.name
        drop.append(dq[0])
        inp.type.tensor_type.elem_type = TensorProto.FLOAT
    # выход: DequantizeLinear → float (QuantizeLinear после него — лишний)
    outs = {}
    for out in g.output:
        if out.type.tensor_type.elem_type == TensorProto.FLOAT:   # float прямо из EPContext — как есть
            outs[out.name] = [d.dim_value for d in out.type.tensor_type.shape.dim]
            continue
        q = by_out.get(out.name)
        if q is None or q.op_type != "QuantizeLinear":
            sys.exit(f"выход {out.name}: ждал QuantizeLinear перед ним")
        dq = by_out.get(q.input[0])
        if dq is None or dq.op_type != "DequantizeLinear":
            sys.exit(f"выход {out.name}: ждал DequantizeLinear перед QuantizeLinear")
        dq.output[0] = out.name
        drop.append(q)
        outs[out.name] = [d.dim_value for d in out.type.tensor_type.shape.dim]
    for n in drop:
        g.node.remove(n)
    del g.output[:]
    for name in sorted(outs):                                   # output_0, output_1
        g.output.append(helper.make_tensor_value_info(name, TensorProto.FLOAT, outs[name]))
    ctx = [n for n in g.node if n.op_type == "EPContext"]
    if len(ctx) != 1:
        sys.exit(f"узлов EPContext {len(ctx)}, ждал один")
    binname = f"qnn-{gen}.bin"
    for a in ctx[0].attribute:
        if a.name == "ep_cache_context":
            a.s = f"./{binname}".encode()
        if a.name == "embed_mode" and a.i != 0:
            sys.exit("контекст встроен в модель (embed_mode=1) — ждал отдельный файл")
    os.makedirs(dst, exist_ok=True)
    onnx.save(m, os.path.join(dst, f"qnn-{gen}.onnx"))
    out_bin = os.path.join(dst, binname)
    if os.path.exists(out_bin):
        os.remove(out_bin)
    try:
        os.link(os.path.join(src, "model.bin"), out_bin)        # 0,6 ГБ — без копии
    except OSError:
        shutil.copyfile(os.path.join(src, "model.bin"), out_bin)
    print(f"{gen}: {dst}/qnn-{gen}.onnx ({os.path.getsize(os.path.join(dst, f'qnn-{gen}.onnx'))} Б) + {binname} "
          f"({os.path.getsize(out_bin) >> 20} МБ); вход {[i.name for i in g.input]} float, выход {sorted(outs)} float")


if __name__ == "__main__":
    main()
