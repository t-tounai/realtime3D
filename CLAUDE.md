# realtime3D

スマホ(京セラ TORQUE G07)のカメラ映像を、端末内のAI深度推定でワイヤフレーム3D表示するAndroidアプリ(Kotlin)。
目標は、風景や走行中の道路を、通信なしの端末単体で表示すること。

## 進め方
- 機能を変える前に計画を示し、りゅうさんの承認をもらう
- `work` ブランチにpush → ビルドし、エミュレーターで動かした画面を `shots` ブランチに保存(リリースはしない)
- `master` にpush → APKをReleasesに公開
- クラウド環境ではAndroid SDKを取得できないため、ビルドはGitHub Actionsで行う
- 公開リポジトリなので、個人情報やAPIキーを入れない。署名鍵 `app/debug.keystore` はテスト専用

## 構成 (app/src/main/java/com/ttounai/realtime3d)
| ファイル | 役割 |
|---|---|
| MainActivity | 画面、操作、カメラ、処理の流れ |
| FrameReader | カメラの1コマを正しい向きの518x518 RGBに直す |
| DepthEngine | AI深度推定。NPU版を試し、だめなら軽量版(CPU)に切り替える |
| DepthStabilizer | 基準合わせと時間方向のならし(線の揺れ対策) |
| DepthMesh | 奥行き → 面・線・輪郭。手前と奥の境目は切り離す |
| WireRenderer | OpenGL ES 3.0での描画 |

## AIモデル
Depth Anything V2 Small (Apache-2.0)。`tools/prepare_models.py` がビルド時に取得して同梱する。gitには入れない。
- `depth_npu.onnx`: Qualcomm版 w8a16、518x518。ONNX Runtime 1.30 + Qualcomm製プラグイン(com.qualcomm.qti:onnxruntime-android-qnn)。旧方式(Microsoft版AAR 1.29 + QNN 2.42)はResizeが対応外になりG07で動かなかった。エミュレーターでは動かせないので実機で確認する
- `depth_lite.onnx`: 8bit軽量版、252x196。CPU用
- 出力は「近いほど大きい」相対値で、実寸の距離ではない

## 動作確認
`files/test.jpg` を置くと、カメラの代わりにその写真を使う(`tools/emulator_test.sh` を参照)。

## 経緯
ブラウザ版(t-tounai/FirstTest の camera3)は、線が絶えず動く・情報が分かりにくい・正面からだと平らな網に見える、が課題だった。
そのため、時間方向の安定化、面＋線の表示、斜めの視点を既定にしている。
