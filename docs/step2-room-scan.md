# ステップ2: 部屋スキャンとマッピング

目標: 部屋を見回すだけで「どこに何が散らかっているか」を、あとで AR で指し示せる位置つきのデータにする。
ステップ3（片付けプランと AR ガイド）はこのマップを入力にする。

## 2026-11-30 実機（XREAL AURA）で確かめたこと

アプリの「接続テスト」タブ →「ARCore の機能を確かめる」（`device/ArProbe.kt`）で確認した。

| 機能 | 結果 |
|---|---|
| 頭の位置（`ArDevice`、`DeviceTrackingMode.SPATIAL`） | 動く。TRACKING になる |
| 平面検出（`PlaneTrackingMode.HORIZONTAL_AND_VERTICAL`） | 動く。数秒で 11 枚、`FLOOR` / `TABLE` のラベルつき |
| ヒットテスト（`hitTest(session, ray)`） | 動く。下向きの光線が 0.83m 先の平面に当たった |
| アンカー作成と永続化（`AnchorPersistenceMode.LOCAL`） | 動く。`persist()` で UUID が返る |
| ARCore を動かしたまま Camera2 で撮影 | 動く。カメラの取り合いは起きない |
| カメラの内部パラメータ（`LENS_INTRINSIC_CALIBRATION`） | **返らない**（null） |
| カメラの取り付け位置（`LENS_POSE_*`） | **返らない**（null） |

必要な権限: `CAMERA`、`android.permission.SCENE_UNDERSTANDING_COARSE`、`android.permission.HEAD_TRACKING`。

カメラ ID 0 の値: 焦点距離 2.4mm、センサー 3.2x2.4mm、出力 1920x1080、向き 0。
ここから水平画角を約 67 度と見積もっている（`scan/CameraModel.kt` の `fromPhysical`）。
カメラと頭のずれ（`HEAD_TO_CAMERA`）は分からないので、いまは「同じ位置・同じ向き」とみなしている。
どちらも装着しての確認で、ラベルの位置ずれを見て直す。

## 仕組み

`scan/RoomScanner.kt` が全体をまとめる。

1. ARCore で頭の姿勢と平面を追い続ける
2. 頭が 0.6 秒ほど止まり、これまで撮ったどの方向からも 30 度以上離れていたら、外向きカメラで1枚撮る（`KeyframePolicy`）。
   カメラはスキャン中ずっと開いたままにしておく（`device/CameraStream.kt`）。「今の方向を撮る」ボタンでも撮れる
3. 縮小した画像を Gemini に送り、片付けが必要な物を枠（`box_2d`、0〜1000 の正規化座標）つきで受け取る（`gemini/ObjectDetection.kt`）
4. 枠の下寄りの点（接地点のあたり）を通る光線を、撮影時の頭の姿勢から飛ばし、平面に当てて3D位置にする。
   当たらなければ枠の中心で試し、それでもだめなら 1.5m 先に「位置は推定」として置く（`ItemPlacer`）
5. 0.45m 以内にある同じ名前かカテゴリの物は1つにまとめる（`RoomMapMerger`）
6. 物ごとにアンカーを作り、名前と優先度のラベルを AR で浮かべる（`ItemMarkers`）
7. 「終了して保存」でアンカーを永続化し、マップを JSON に保存する。「前回のマップを表示」で UUID からアンカーを読み直してラベルを出し直す

数値の多くは仮の値（コード中に provisional と書いてある）。実機の結果を見て調整する。

## マップの形式（`room_map.json`、version 1）

保存先はアプリ専用領域の `files/scan/`。撮影画像も同じ場所に `keyframe_<id>.jpg` として置く。
座標は ARCore の空間（メートル、y が上）。アプリを開き直すと原点が変わることがあるので、
ステップ3では座標そのものより `anchor_uuid` からアンカーを読み直して使う。

```json
{
  "version": 1,
  "items": [
    {
      "id": "…",
      "name": "脱いだ服",
      "category": "衣類",
      "suggested_action": "洗濯かごに入れる",
      "priority": 1,
      "position": [0.12, -1.05, -1.40],
      "placement": "PLANE_HIT",
      "surface": "FLOOR",
      "anchor_uuid": "…",
      "anchor_local_pose": [0.1, 0.08, -0.2, 0, 0, 0, 1],
      "keyframe_id": 3,
      "box_2d": [620, 410, 880, 640],
      "seen_count": 2
    }
  ],
  "keyframes": [
    { "id": 3, "file": "keyframe_3.jpg", "timestamp_ms": 0, "head_position": [0, 0, 0], "head_rotation": [0, 0, 0, 1], "item_count": 4 }
  ],
  "planes": [
    { "label": "FLOOR", "center": [-0.98, -1.06, 0.18], "width_m": 2.09, "depth_m": 1.04 }
  ]
}
```

- `placement`: `DEPTH_HIT`（深度）、`PLANE_HIT`（平面）、`ESTIMATED`（床の高さか決め打ちの距離）、`MANUAL`（手で奥行きを直した）
- `box_2d`: 撮影画像内の枠 `[ymin, xmin, ymax, xmax]`（0〜1000）
- `planes`: 保存した時点の平面。ステップ3で Gemini にプランを作らせるときに部屋の広さの手がかりにする

## 実機スキャンで分かったこと（2026-11-30）

- ホーム空間では 3D コンテンツを出せない（空間の機能が SPATIAL_AUDIO だけ）。スキャン中とマップ表示中はフル空間に切り替える
- 床に平らな物は平面ヒットで合う。服の山や袋は光線が物を通り抜けて奥の床に当たるので、深度マップを使う
- 深度は左右の目ごとに 320x320（smooth）。0行目が上。視野角は RenderViewpoint と同じ（左右 ±29.6°、上下 ±18.3°）
- 開始直後は平面も深度もまだ揃っていない。そこで「見回す（MAPPING）→ 撮影（CAPTURING）」の2段階にした。見回している間は深度をパネルの画像で見せる
- 平面を AR の板で見せる案は、部屋の形が複雑で段ボールなどが平面にならず、発熱も大きかった（熱状態 SEVERE）のでやめた。位置は深度を優先し、深度の範囲外（カメラの画角の方が広い）だけ平面を使う
- 発熱対策: カメラは撮るときだけ開く（開きっぱなしだと 30fps で JPEG を作り続ける）。深度の画像の更新は見回し中だけ、1秒ごと
- アンカーは同時に約16個まで（AnchorCreateResourcesExhausted）。近くの物（1.2m 以内）で1つのアンカーを共有し、アンカーからの相対姿勢（`anchor_local_pose`）を保存する
- 鏡に映った物を拾うことがあったので、プロンプトで除くよう指示した
- 開発メモ: グラス側の画面は `adb exec-out screencap -p -d <XREAL の display id>` で撮れる

- 深度の信頼度は AURA でも取れる（0〜255）。見ている方向の中央部が十分確かなときだけ、目の前に3秒のカウントダウンを出して撮る
- 形のはっきりした物はおおむね正しい位置に出る。暗い所や物が重なった所は手前に出やすい。Gemini の枠から決める方向は正確なので、一覧から奥行きだけ 10cm ずつ前後に動かせるようにした（`DepthAdjust`、placement は `MANUAL`）

- AR のラベルは手で直せる: ポインターを合わせると、今の頭からラベルへの線の上で今の深度マップを探し、15cm 以上離れた面があれば半透明のゴーストを出す。ラベルをタップでそこへ移す。ドラッグでも動かせる（`LabelAdjuster`）
- 信頼度は撮影時の中央値 220〜240 程度、最小 0。しきい値 128 で様子を見る
- アンカーの共有はうまくいった（22 件をアンカー 4 個で保存。AURA の再起動後も 22 件すべて復元）
- 2026-11-30 21:16 に AURA が勝手に再起動した。原因はシステム UI のクラッシュ（`OpenXrPersistenceActions::UpdateSharedAnchors` の中の `decStrong() called ... too many times`）。アンカーの永続化まわりのシステム側の不具合と思われる。再現するか様子を見る

## 未確認・次にやること

- 装着して部屋を見回し、ラベルが物の上に出るか（画角と、カメラと頭のずれの補正）
- 撮影時の頭の姿勢とカメラ画像の時刻のずれ（頭が止まったときだけ撮ることで小さくしている）
- アプリを開き直したあと、永続化したアンカーが同じ場所に戻るか
- 1 回のスキャンで Gemini を呼ぶ回数（いまは最大 16 枚）と、かかる時間
