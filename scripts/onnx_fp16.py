"""ONNX 模型權重改存 FP16（export_web_models.py、export_clap.py 共用）。"""
from pathlib import Path

import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto


def fp16_weights(src: Path, dst: Path, skip_prefix: str | None = None):
    """把大的 float32 權重改存 FP16，後面接一個 Cast 轉回 FP32（ORT 載入時會先算好，計算仍是 FP32）。

    skip_prefix：名稱是這個開頭的權重保持 FP32（例如聲音前處理的 DFT 係數，要精準）。
    """
    m = onnx.load(str(src))
    g = m.graph
    new_inits, casts = [], []
    for init in g.initializer:
        if skip_prefix and init.name.startswith(skip_prefix):
            new_inits.append(init)
            continue
        if init.data_type == TensorProto.FLOAT and int(np.prod(init.dims)) >= 64:
            arr = numpy_helper.to_array(init)
            if np.abs(arr).max() < 65000:
                h = numpy_helper.from_array(arr.astype(np.float16), init.name + "__fp16")
                new_inits.append(h)
                casts.append(helper.make_node("Cast", [h.name], [init.name], to=TensorProto.FLOAT,
                                              name=init.name + "__cast"))
                continue
        new_inits.append(init)
    del g.initializer[:]
    g.initializer.extend(new_inits)
    # 舊版 ONNX 檔（例如 SFace）把權重也列成圖的輸入；改成 Cast 產生後要從輸入移除，否則名稱重複
    converted = {c.output[0] for c in casts}
    keep_inputs = [i for i in g.input if i.name not in converted]
    del g.input[:]
    g.input.extend(keep_inputs)
    nodes = list(g.node)
    del g.node[:]
    g.node.extend(casts + nodes)
    onnx.checker.check_model(m)
    onnx.save(m, str(dst))
