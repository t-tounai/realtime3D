import glob, time, collections
import numpy as np, onnx, onnxruntime as ort
from PIL import Image
from skimage import data
q = glob.glob('q/**/*.onnx', recursive=True)[0]
for p in (q, 'small.onnx'):
    m = onnx.load(p, load_external_data=False)
    print(p, 'opset', [(o.domain, o.version) for o in m.opset_import])
    print(' in', m.graph.input, ' out', m.graph.output)
    print(collections.Counter(n.op_type for n in m.graph.node))
    print(' first', [(n.op_type, list(n.input)) for n in m.graph.node[:6]], ' last', [(n.op_type, list(n.output)) for n in m.graph.node[-4:]])
img = Image.fromarray(data.stereo_motorcycle()[0]).convert('RGB')
def chw(w, h): return (np.asarray(img.resize((w, h), Image.BILINEAR), np.float32) / 255).transpose(2, 0, 1)[None]
mean = np.array([.485, .456, .406], np.float32).reshape(1, 3, 1, 1); std = np.array([.229, .224, .225], np.float32).reshape(1, 3, 1, 1)
sb = ort.InferenceSession('small.onnx', providers=['CPUExecutionProvider'])
ref = sb.run(None, {sb.get_inputs()[0].name: (chw(518, 518) - mean) / std})[0].squeeze()
print('ref', ref.shape, ref.min(), ref.max())
for w, h in ((518, 518), (336, 252), (252, 196)):
    x = (chw(w, h) - mean) / std; t = time.time(); r = sb.run(None, {sb.get_inputs()[0].name: x})[0].squeeze(); dt = time.time() - t
    r5 = np.asarray(Image.fromarray(r).resize((518, 518), Image.BILINEAR)); print('small', w, h, r.shape, 'ms', dt * 1000, 'corr', np.corrcoef(r5.ravel(), ref.ravel())[0, 1])
sa = ort.InferenceSession(q, providers=['CPUExecutionProvider'])
i = sa.get_inputs()[0]; print(i, sa.get_outputs()[0])
for name, x in (('raw01', chw(518, 518)), ('norm', (chw(518, 518) - mean) / std)):
    if 'uint16' in i.type: x = np.clip(x * 65535, 0, 65535).astype(np.uint16)
    if i.shape[-1] == 3: x = x.transpose(0, 2, 3, 1)
    r = sa.run(None, {i.name: x})[0].squeeze().astype(np.float32)
    print(name, r.shape, r.min(), r.max(), 'corr', np.corrcoef(r.ravel(), ref.ravel())[0, 1])
