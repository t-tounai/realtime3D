"""エミュレーターでの動作確認に使う写真を用意する。"""
from PIL import Image
from skimage import data
import urllib.request
room = Image.fromarray(data.stereo_motorcycle()[0]).convert("RGB")
w, h = room.size
room.crop(((w - h * 4 // 3) // 2, 0, (w + h * 4 // 3) // 2, h)).resize((640, 480)).save("photo1.jpg")
try:
    # KITTI形式の道路画像 (OpenCVの見本ではなく、YOLO系の見本画像を利用)
    urllib.request.urlretrieve("https://raw.githubusercontent.com/open-mmlab/mmdetection/main/demo/demo.jpg", "road.jpg")
    road = Image.open("road.jpg").convert("RGB")
except Exception as e:
    print("道路画像なし:", e)
    road = Image.fromarray(data.coffee()).convert("RGB")
w, h = road.size
cw = min(w, h * 3 // 4)
road.crop(((w - cw) // 2, 0, (w + cw) // 2, h)).resize((480, 640)).save("photo2.jpg")
