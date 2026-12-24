"""AIモデルを取得し、アプリに同梱する形へ整える(GitHub Actionsで実行)。

depth_npu.onnx  : Qualcomm版 Depth Anything V2 Small (NPU用, 518x518固定)
depth_lite.onnx : 同じモデルの軽量版 (CPU用, 入力サイズ自由)
"""
import hashlib, os, sys, urllib.request, zipfile
import numpy as np
import onnx
import onnxruntime as ort
from onnx import TensorProto, helper, numpy_helper

OUT = "app/src/main/assets"
NPU_URL = "https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/depth_anything_v2/releases/v0.67.0/depth_anything_v2-onnx-w8a16.zip"
NPU_SHA = "225fd0852769cf33af50f8d7852f4a24d551bdb0eb8391000596e170b65dc249"
LITE_URL = "https://huggingface.co/onnx-community/depth-anything-v2-small/resolve/main/onnx/model_quantized.onnx"
LITE_SHA = "fcf51f1b230362b28690bb9d1809bf0431f29cad20534e3f589bd7285547f20d"


def download(url, path, sha):
    urllib.request.urlretrieve(url, path)
    actual = hashlib.sha256(open(path, "rb").read()).hexdigest()
    if actual != sha:
        sys.exit(f"ハッシュ不一致: {url} {actual}")


def fold_weights(model):
    """float32の重みを量子化済み(8bit)の値に置き換え、ファイルを小さくする。"""
    graph = model.graph
    init = {t.name: t for t in graph.initializer}
    targets = [n for n in graph.node if n.op_type == "QuantizeLinear" and all(i in init for i in n.input)]
    names = {i for n in targets for i in n.input}
    sub = helper.make_graph(targets, "fold", [],
                            [helper.make_tensor_value_info(n.output[0], TensorProto.UNDEFINED, None) for n in targets],
                            [init[i] for i in names])
    for o, n in zip(sub.output, targets):
        o.type.tensor_type.elem_type = init[n.input[2]].data_type
    sub_model = helper.make_model(sub, opset_imports=model.opset_import, ir_version=model.ir_version)
    values = ort.InferenceSession(sub_model.SerializeToString(), providers=["CPUExecutionProvider"]).run(None, {})
    for n, v in zip(targets, values):
        graph.node.remove(n)
        graph.initializer.append(numpy_helper.from_array(v, n.output[0]))
    used = {i for n in graph.node for i in n.input}
    for t in list(graph.initializer):
        if t.name not in used:
            graph.initializer.remove(t)
    print("まとめた重み:", len(targets))


def float_io(model):
    """入出力をuint16からfloatに変える(Java APIがuint16の入力に対応しないため)。"""
    graph = model.graph
    src = graph.input[0]
    first = next(n for n in graph.node if src.name in n.input)
    dst = graph.output[0]
    last = next(n for n in graph.node if dst.name in n.output)
    q_in = helper.make_node("QuantizeLinear", ["image_f", first.input[1], first.input[2]], [src.name], "io_in")
    q_out = helper.make_node("DequantizeLinear", [dst.name] + list(last.input[1:]), ["depth_f"], "io_out")
    graph.node.insert(0, q_in)
    graph.node.append(q_out)
    del graph.input[:]
    del graph.output[:]
    graph.input.append(helper.make_tensor_value_info("image_f", TensorProto.FLOAT, [1, 3, 518, 518]))
    graph.output.append(helper.make_tensor_value_info("depth_f", TensorProto.FLOAT, [1, 1, 518, 518]))


os.makedirs(OUT, exist_ok=True)
os.makedirs("models", exist_ok=True)
download(LITE_URL, OUT + "/depth_lite.onnx", LITE_SHA)
download(NPU_URL, "models/npu.zip", NPU_SHA)
zipfile.ZipFile("models/npu.zip").extractall("models")
src = "models/depth_anything_v2-onnx-w8a16/depth_anything_v2_onnx/depth_anything_v2.onnx"
model = onnx.load(src)
fold_weights(model)
float_io(model)
onnx.save(model, OUT + "/depth_npu.onnx")

# 加工の前後で結果が変わらないことを確かめる
x = np.random.default_rng(0).random((1, 3, 518, 518), np.float32)
before = ort.InferenceSession(src, providers=["CPUExecutionProvider"])
q = np.clip(np.rint(x / 2.101432801282499e-05) + 9979, 0, 65535).astype(np.uint16)
a = before.run(None, {"image": q})[0].astype(np.float32) * 0.000200810085516423
b = ort.InferenceSession(OUT + "/depth_npu.onnx", providers=["CPUExecutionProvider"]).run(None, {"image_f": x})[0]
print("加工前後の最大差:", np.abs(a - b).max(), "値の範囲:", a.min(), a.max())
assert np.abs(a - b).max() < 0.05 * (a.max() - a.min())
for f in os.listdir(OUT):
    print(f, os.path.getsize(OUT + "/" + f) // 1024, "KB")
