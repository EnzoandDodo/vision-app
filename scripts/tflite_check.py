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


# 手機 GPU 的 OpenGL 後端有實作的 TFLite 運算（OpenCL 支援更多，例如 TRANSPOSE、BATCH_MATMUL）
GL_OPS = {
    "ADD", "SUB", "MUL", "AVERAGE_POOL_2D", "MAX_POOL_2D", "CONCATENATION", "CONV_2D", "DEPTHWISE_CONV_2D",
    "DEQUANTIZE", "LOGISTIC", "PAD", "RESHAPE", "RESIZE_NEAREST_NEIGHBOR", "RESIZE_BILINEAR", "SOFTMAX",
    "STRIDED_SLICE", "SLICE", "TILE", "FULLY_CONNECTED",
}


def gl_problems(p: Path) -> list:
    """回傳 OpenGL 後端跑不了的地方：沒有實作的運算，或 MUL/ADD 的廣播方式不支援。

    兩個執行期輸入的 MUL/ADD（依 TFLite GPU 的 model_builder 和 gl/kernels/mul.cc、add.cc）：
      先把「較大」的輸入放第一個（第二個的高寬都不比較大、channel 相同時才交換）
      MUL：第二個輸入每一維要和第一個一樣，或是 1
      ADD：形狀要完全一樣，或第二個的高寬都是 1、channel 一樣
    """
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(str(p))
    ops = it._get_ops_details()
    bad = sorted({op["op_name"] for op in ops} - GL_OPS)
    shapes = {d["index"]: [int(x) for x in d["shape"]] for d in it.get_tensor_details()}
    runtime = {d["index"] for d in it.get_input_details()}
    for op in ops:
        runtime.update(op["outputs"])
    for op in ops:
        if op["op_name"] not in ("MUL", "ADD") or len(op["inputs"]) != 2:
            continue
        a, b = op["inputs"]
        if a not in runtime or b not in runtime or a == b:
            continue
        s0, s1 = shapes[a], shapes[b]
        if len(s0) != 4 or len(s1) != 4:
            continue
        if s0[1] <= s1[1] and s0[2] <= s1[2] and s0[3] == s1[3]:
            s0, s1 = s1, s0
        if op["op_name"] == "MUL":
            ok = all(y == x or y == 1 for x, y in zip(s0[1:], s1[1:]))
        else:
            ok = s0 == s1 or (s1[1] == 1 and s1[2] == 1 and s1[3] == s0[3])
        if not ok:
            bad.append(f"{op['op_name']} 廣播 {shapes[a]} x {shapes[b]}")
    return bad
