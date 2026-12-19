"""TFLite 模型檢查：手機 GPU 只接受 batch=1。"""
from pathlib import Path


def batch_problems(p: Path) -> list:
    """回傳運算結果第一維不是 1 的地方（權重的 DEQUANTIZE 不算）。

    onnx2tf 有時會把某個維度（例如注意力層的 100、或分成 4 個 head）放到 batch，
    CPU 跑得動，但手機 GPU 會拒絕（Batch size mismatch / Unrecognized Write selector）。
    """
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(str(p))
    shapes = {d["index"]: [int(x) for x in d["shape"]] for d in it.get_tensor_details()}
    bad = []
    for op in it._get_ops_details():
        if op["op_name"] == "DEQUANTIZE":
            continue
        for i in op["outputs"]:
            s = shapes[i]
            if len(s) >= 2 and s[0] != 1:
                bad.append((op["op_name"], s))
    return bad
