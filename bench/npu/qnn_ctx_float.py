#!/usr/bin/env python3
"""Готовый граф QNN от AI Hub (precompiled_qnn_onnx, bench/npu/aihub_ctx.py) → файлы для приложения.

AI Hub отдаёт model.onnx (узел EPContext со ссылкой на контекст QNN) и model.bin (сам контекст, ~0,6 ГБ). Вход и выход —
по-разному: у v68 uint16 (сетка QDQ-модели приложения, вокруг EPContext — пары DequantizeLinear/QuantizeLinear), у v69
float прямо в EPContext (квантует сам граф QNN). А в Java ONNX Runtime 1.29 тензоров uint16 нет. Поэтому здесь вход и выход
снова float, как у npu/encoder-npu.onnx, которую приложение грузило раньше: снаружи от узлов AI Hub — свой
QuantizeLinear у входа и DequantizeLinear у выхода (их ORT считает на процессоре, контекст — на NPU). Выходы — в порядке output_0 (признаки), output_1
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
    # --inputs a,b — другие имена входов (только для проверки обёртки на AI Hub, aihub_ctx.py wrapcheck: по родным
    # именам его стенд сам квантует поданные данные под контекст и обёртку не прогоняет)
    rename = sys.argv[sys.argv.index("--inputs") + 1].split(",") if "--inputs" in sys.argv else None
    m = onnx.load(os.path.join(src, "model.onnx"), load_external_data=False)
    g = m.graph
    by_out = {o: n for n in g.node for o in n.output}
    users = {}
    for n in g.node:
        for i in n.input:
            users.setdefault(i, []).append(n)
    # uint16 на краях (v68, 7 Gen 4, Q-6690): узлы AI Hub (пары DequantizeLinear → QuantizeLinear у EPContext) — ровно
    # как есть, снаружи — свой QuantizeLinear у входа (float → uint16) и DequantizeLinear у выхода (uint16 → float) с
    # той же сеткой. AI Hub 10.11: без пар AI Hub (float → Q → EPContext → DQ) граф на A73 не шёл («memory usage
    # exceeded device limits»), исходный — шёл.
    new_nodes = []
    for inp in g.input:
        if inp.type.tensor_type.elem_type == TensorProto.FLOAT:   # v69+: float сразу в EPContext — как есть
            continue
        dq = [n for n in users.get(inp.name, []) if n.op_type == "DequantizeLinear"]
        if len(dq) != 1:
            sys.exit(f"вход {inp.name}: ждал один DequantizeLinear, а их {len(dq)}")
        q16 = inp.name + "_u16"
        dq[0].input[0] = q16
        new_nodes.append(helper.make_node("QuantizeLinear", [inp.name, dq[0].input[1], dq[0].input[2]], [q16], name=q16 + "_q"))
        inp.type.tensor_type.elem_type = TensorProto.FLOAT
    outs = {}
    tail = []
    for out in g.output:
        outs[out.name] = [d.dim_value for d in out.type.tensor_type.shape.dim]
        if out.type.tensor_type.elem_type == TensorProto.FLOAT:   # float прямо из EPContext — как есть
            continue
        q = by_out.get(out.name)
        if q is None or q.op_type != "QuantizeLinear":
            sys.exit(f"выход {out.name}: ждал QuantizeLinear перед ним")
        q16 = out.name + "_u16"
        q.output[0] = q16
        tail.append(helper.make_node("DequantizeLinear", [q16, q.input[1], q.input[2]], [out.name], name=q16 + "_dq"))
    for n in reversed(new_nodes):
        g.node.insert(0, n)
    g.node.extend(tail)
    del g.output[:]
    for name in sorted(outs):                                   # output_0, output_1
        g.output.append(helper.make_tensor_value_info(name, TensorProto.FLOAT, outs[name]))
    if rename:
        for inp, new in zip(g.input, rename):
            for n in g.node:
                for k, x in enumerate(n.input):
                    if x == inp.name: n.input[k] = new
            inp.name = new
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
