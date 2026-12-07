# 顔検出の製品統合設計（設計素案）

[Issue #589](https://github.com/reitojike/cinematic-camera/issues/589)（[#79](https://github.com/reitojike/cinematic-camera/issues/79) 配下）の設計素案です。
現像時に端末で顔の範囲を得て、Stage Clear の顔保護（赤みの抑え・白飛びガード）と現像時の測光へ接続するための、所有・座標・マスク・適用順序・状態の扱いを記録します。

- この文書は **設計の提案** です。マージ済みの製品契約は [Living Spec](../specs/README.md) が正本であり、この文書だけでは置き換えません。契約の変更が必要な点は末尾の「Living Spec への反映候補」に分けています。
- 実装・依存追加・実機操作・実写評価はこの文書の範囲外です。文中のクラス名・API 名で **（仮称）** と付けたものは提案上の名前で、リポジトリには存在しません。それ以外の名前は 2026-12-02 時点の main（`434e5e02`）で実在を確認したものです。
- 文中の数値は、出典を付けたもの以外は試算または目安です。実測ではありません。

## 0. 前提と未確定の入力

### 確定している前提（2026-12-02 の本人決定、#79 の記録）

- 第1候補は Play 版（unbundled）ML Kit。試してみて問題があれば bundled ML Kit へ切り替える。
- 容量の目安（製品配布での増分 ≤20MB）は採否の障害にしない。
- 条件別のフル精度評価は前提にしない。
- 顔検出評価の合格閾値は 2026-12-01 に固定済み（#79 のコメント）。FP（誤検出）は FN（見逃し）より厳しく扱う。理由は、見逃しなら中央測光に戻るので安全側だが、誤検出は誤った測光・マスクを生むため。
- ML Kit の利用ログ・診断ログの送信は許容する。画像と顔検出結果の送信は許可に含めない（#79、2026-11-14 の本人方針）。
- §9 の判断論点 J1〜J5 は 2026-12-02 にすべて決定済みです（内容は §9）。要旨：J1 顔測光は暫定式で始める／J2 検出が失敗・未準備のときは本番保存を止め再試行を案内する／J3 撮影時 AE は当面何もしない（C0）／J4 検出結果は編集記録と一緒に残す（P2、編集時の任意再検出付き）／J5「顔保護なし」表示は現状のまま（Stage Clear では非表示）。

### 未確定の入力（この文書では確定扱いにしない）

| 項目 | 状態 | 決まる場所 |
|---|---|---|
| Play 版 / bundled の最終確定 | **未確定**。Play 版の試行確認が別途進行中 | 試行確認の結論 |
| FAST / ACCURATE の選択 | **未確定** | 同上、または製品接続の段階（#79 の 2026-12-02 決定） |
| minFaceSize と検出入力の長辺 L | **未確定**（§2.3） | 試行確認・製品接続の段階 |
| 顔測光の式の詳細（測光に使う顔の選択規則、統計と目標輝度の調整値） | 暫定式で始めることは決定済み（§4.3、§9 J1）。詳細は暫定式の実物確認を踏まえて調整する | 実装と実物確認の段階 |

両方式に共通する設計は §1〜§5 の本文に、方式の確定後に分かれる点は §7 にまとめます。

## 1. 検出器の所有・ライフサイクルと CameraProbe との関係

### 1.1 現状（実物で確認したこと）

- 製品の現像経路は GPU が既定です（[develop spec の GPU 編集経路](../specs/develop/spec.md)）。写真を開くときに [`DefaultStageClearGpu.openPhoto`](../app/src/main/java/dev/cinematic/p0/gpu/StageClearGpu.kt) が [`StageClearPreviewInput.analyze`](../app/src/main/java/dev/cinematic/p0/gpu/StageClearPreviewInput.kt) を **写真ごとに1回** 呼び、中央 p97 の base EV（`GpuPhotoAnalysis.meteredBaseEv`）を求めます。フレームごとには求め直しません（[GPU_ENGINE §4.3](GPU_ENGINE.md)）。
- 原寸保存は [`Original24Attempt`](../app/src/main/java/dev/cinematic/p0/jpegrender/original/Original24Attempt.kt) が原寸ラスタを長辺1024へ縮小した中央 RGB（`OriginalFields.reduceCentralRgb`）から `R7PreviewInputs.meterCentralRgb` で **自分で測り直します**。つまり、測光する場所はプレビューと保存の2か所です。
- 顔の状態はどちらの経路も未実行です。[`R7PreviewInputs.FaceDetectionStatus`](../app/src/main/java/dev/cinematic/p0/raw/R7PreviewInputs.kt) は `NOT_RUN` だけで、[`Original24PreviewSession`](../app/src/main/java/dev/cinematic/p0/jpegrender/original/Original24PreviewSession.kt) の scope は `PRELIMINARY_ORIGINAL_NO_FACE_NO_VERIFIED_EV` です（撮影時の自動現像意図 `CaptureDevelopIntent` は撤去済みで、撮影後の自動現像要求は作られません）。
- [`CameraProbe`](../app/src/main/java/dev/cinematic/p0/CameraProbe.kt) は CameraX の `Preview` と `ImageCapture` を bind し（`ImageAnalysis` はありません）、`Camera2Interop.Extender.setSessionCaptureCallback` で `TotalCaptureResult` を観測だけしています（コード中の注記: "Observe only: never operate CameraX's CameraDevice / session."）。顔検出モード（`STATISTICS_FACE_DETECT_MODE`）や `CONTROL_SCENE_MODE_FACE_PRIORITY` は設定しておらず、能力（`STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES`）も報告していません（`app/src/main` を grep して該当なし）。

### 1.2 設計

1. **現像時の顔検出は CameraProbe に持たせない。** 検出の対象は「写真（DNG 原本）」です。撮影直後の自アプリ DNG も、Files から選んだ外部 DNG も同じ経路で扱います。CameraProbe は撮影セッションの所有者なので、撮影と無関係な外部 DNG の検出を持たせると所有がねじれます。撮影時の Camera2 顔統計・AE 顔優先は、現像時の検出とは別系統として §6 で扱います。
2. **検出の実行は「写真ごとの初回解析」の中に置く。** 実行タイミングは、プレビューでは既存の `openPhoto` の解析（`StageClearPreviewInput.analyze` と同じ段）、保存では `Original24Attempt` の `ANALYSIS_REDUCE` / `CONTROL_PREPARE` と同じ段です。新しい controller・キュー・画像解析の事前処理（preflight）は増やしません（#79 の境界「別controllerや二重画像解析preflightは増やさず、既存枠を使う」を継承）。撮影優先・温度・取消・OS 低メモリ判定・カメラ利用中の受付待ちといった既存の受付条件は、その段の所有者が持っているものをそのまま引き継ぎます。
3. **検出結果は写真単位の不変値** `FaceAnalysisResult`（仮称）とし、§5.3 の束縛キーで照合します。プレビューと保存は同じ結果を使います。結果は編集記録と一緒に残し（§5.4、決定済みの P2）、保存・再保存は残した結果を使います。自動では再検出せず、再検出は編集画面で利用者が明示的に操作した場合に限ります（実行したら残した結果を差し替えます）。束縛キーが一致しない結果は使わず NOT_RUN として扱います（§5.3）。
4. **SDK の検出器クライアントは、プロセス内で1つだけ持つ遅延生成の所有者** `FaceDetectorOwner`（仮称）に置きます。
   - 同時に走る推論は1件だけです。待ち行列は増やさず、実行中に別の写真の要求が来たら、古い要求の結果を捨てる前提で完了を待ちます。
   - 取消: `Task` の待機を中断しても native 側の推論は止まりません。入力 Bitmap は **推論の完了（成功・失敗）を待ってから** 解放します。PR #406 の評価構成の `DetectorFactory`（Play 版）も同じ扱いで、"A cancelled wait does not cancel native work. Drain completion before releasing input." と注記しています。
   - 解放: `onTrimMemory >= TRIM_MEMORY_UI_HIDDEN`（20）と、プレビュー所有者を閉じる既存条件に合わせて、実行中でなければ `close()` します。写真の切替だけでは閉じません。初回呼び出し（first-call）の目安 ≤500ms を毎写真で払わないためです。
   - 保存（foreground export）の所有者は、プレビュー用の検出器と寿命を共有しません。保存側で再検出が必要なときは、同じ `FaceDetectorOwner` を **直列に** 借りるか、保存専用のインスタンスを作って使い終わったら閉じます。どちらにするかは実装時の資源計測で決めます（未確認事項 U5）。
5. **撮影との競合**: 検出は撮影中の処理より優先度を下げます。既存の受付（撮影優先）に従い、カメラ使用中に新規の検出を始めません。リアルタイム検出（ImageAnalysis）はこの設計の対象外です。

## 2. 入力 geometry・回転・crop と顔座標の対応

### 2.1 基準座標系：向きを適用した可視ラスタ

- 基準座標系は「LibRaw の出力で、crop（`cropLeft` / `cropTop`、`sourceWidth` × `sourceHeight`）の後に向き（EXIF Orientation 1〜8）を適用した可視ラスタ」とします。寸法は [`Original24PreflightGeometry`](../app/src/main/java/dev/cinematic/p0/jpegrender/original/Original24Preflight.kt) の `outputWidth` × `outputHeight`（= [`OriginalRasterGeometry`](../app/src/main/java/dev/cinematic/p0/rawcapture/OriginalRenderEvidence.kt) の `orientedWidth` × `orientedHeight`）です。
- プレビュー入力（`Original24PreviewSession` が原寸ラスタを長辺1024以下・786,432画素以下へ BOX 縮小したもの、[develop spec](../specs/develop/spec.md)）も、原寸保存のラスタも、この座標系から作られています。そこで、顔の座標はこの座標系の **正規化座標**（0〜1、画素の辺を基準）で持ちます。
- 向きは検出の前に適用済みなので、ML Kit には `InputImage.fromBitmap(bitmap, 0)`（回転0）で渡します。向きの適用後に座標を回し直す処理は持ちません。左右反転を含む向き（2/4/5/7）も、LibRaw の向き適用で解決済みとして扱います。前面カメラの反転の扱いは未確認です（U3）。

### 2.2 検出入力の導出（正本入力）

1. 入力は基準座標系の **線形 sRGB/D65 ラスタ**（AS_SHOT、R7 の前）です。
2. 長辺 L に BOX 縮小します（L は §2.3）。縦横の倍率は別々に持ちます（`floor` 丸めで縦横比がわずかにずれるため）。
3. 検出用の表示変換をかけます：露出の正規化 → sRGB OETF → 8bit → 不透明 `ARGB_8888`。この変換は **検出専用** で、版（`detectorInputVersion`、仮称）を付けます。測光とマスクの画素値には使いません。
   - 露出の正規化をしないと、暗いステージの顔が黒くつぶれて見逃されます。PC の第8回の試行（[`r8_face.py`](../tools/raw_baseline/r8_face.py) の `detection_image`）は p99 正規化とヒストグラム平坦化を使いましたが、これは Haar 用の診断で、ML Kit 向けの最適値は未確認です（U1）。最初の案は「中央 p97 の base EV（既存 `R7PreviewInputs` と同じ値）を掛けてから sRGB 化」とし、平坦化はしません。
4. **埋め込み JPEG は正本入力にしない。** DNG 内の埋め込みプレビュー JPEG、撮影時の仮 JPEG、`ImageDecoder` で DNG を開いた結果は使いません。理由は3つあります。(a) crop・向き・トーンが可視ラスタと一致する保証がない。(b) 原本の fingerprint と線形デコードに束縛できない。(c) Skia の DNG 経路は埋め込み JPEG を選ぶことがある（[dng-input.md](../specs/015-stage-clear-android/dng-input.md)）。

### 2.3 検出入力の長辺 L（未確定、方式の確定と一緒に決める）

- 候補 A：プレビュー入力と同じ（長辺1024以下・786,432画素以下）。プレビューの解析段でそのまま作れます。
- 候補 B：原寸ラスタからの別縮小（例：長辺2048）。小さな顔に強い一方、メモリと時間が増えます。
- 判断の材料：ML Kit の公式の目安は「顔 100×100 画素以上」です（[tools/raw_baseline/README](../tools/raw_baseline/README.md) の候補比較に記載。公式ページは [ML Kit Android](https://developers.google.com/ml-kit/vision/face-detection/android)）。3:2 で L=1024 だと短辺は約682画素なので、評価対象の下限「顔 bbox 短辺 ÷ 画像短辺 ≥ 5%」の顔は約34画素にしかなりません。PR #406 の評価構成は最大4MP・minFaceSize 0.1 でした。L と minFaceSize は合わせて決める必要があり、Play 版の試行確認と FAST/ACCURATE の選択の入力にします。
- どちらの候補でも §2.1 の正規化座標で結果を持つので、§3 以降の設計は変わりません。

### 2.4 座標の変換と丸め

- ML Kit の `Face.getBoundingBox()` は検出入力の画素座標の整数 `Rect` です（PR #406 の `DetectorFactory` で `left/top/width/height` を取り出しています）。これを正規化します：`u0 = left / w_det`、`v0 = top / h_det`、`u1 = right / w_det`、`v1 = bottom / h_det`（辺を基準）。
- 画像外へはみ出した枠は **切り詰めずに保持** します（[編集の現行仕様「顔保護マスク」](../specs/develop/spec.md#顔保護マスク旧028の集約)「画像外の枠を楕円化の前に切らない」）。
- 対象ラスタ（幅 W_t × 高さ H_t）への写像は `x = u × W_t`。[`DetectedFaceMasks.fromBoxes`](../app/src/main/java/dev/cinematic/p0/raw/DetectedFaceMasks.kt) は整数枠・各辺1〜1024・座標 −4096〜4096 を要求するので、左上は `floor`、右下は `ceil`、幅と高さは最小1、という丸め規則を固定し、合成テストで検証します（#79 評価計画の段階 A：向き1〜8・crop・丸めと、24MP 原寸から1024px・帯座標への変換）。
- 保護マスク・測光 ROI・R7 の foundation ROI は用途が違うので、同じものとして扱いません（[tools/raw_baseline/README の #79 節](../tools/raw_baseline/README.md)）。顔検出の結果は foundation ROI へ自動では流しません。製品の foundation ROI は空のままです（[GPU_ENGINE §4.6](GPU_ENGINE.md) の表「ROI は空（全 0）。製品でも楕円なし」）。

## 3. stage_clear と同じ形の顔マスク

### 3.1 形式（既存契約の再利用）

- 画像と同じ寸法の 0〜1 の soft マスクです（[014 spec](../specs/014-stage-clear-v1/spec.md)「顔の範囲: 画像と同じ大きさの0〜1のマスク」、[015 spec](../specs/015-stage-clear-android/spec.md) FR-002）。型は [`FaceMask`](../app/src/main/java/dev/cinematic/p0/raw/LinearSrgbImage.kt) です。
- 枠からマスクを作る式は PC の `r10h_refine.face_area` と同じで、Android 側は `DetectedFaceMasks.fromBoxes` が実装済みです（[顔保護マスク](../specs/develop/spec.md#顔保護マスク旧028の集約)）：面積の大きい順に最大6枠、中心 `(x+w/2, y+h×.62)`、半径 `(max(w×.58,1), max(h×.72,1))`、`clip((1.25−r)/.35, 0, 1)`、画素ごとの最大値で合成。**検出器が変わってもこの式は変えません。** YuNet と ML Kit で枠の取り方が違う点（[014 handoff](../specs/014-stage-clear-v1/handoff.md)「楕円の比率は移植時に比べる」）は、評価で比べる論点として残します。
- 0 のマスクは「未実行」「失敗」「0件」のどれも意味しません（[顔保護マスク](../specs/develop/spec.md#顔保護マスク旧028の集約)）。状態は §5 で別に持ちます。

### 3.2 Stage Clear 側との接続点（実物で確認）

| 接続点 | 現状 | 顔検出をつなぐときに要ること |
|---|---|---|
| CPU 参照 [`StageClearProtections.finish`](../app/src/testSupport/java/dev/cinematic/p0/raw/StageClearProtections.kt)（testSupport） | `faces: FaceMask` と `faceCutFactorOverride` を受け取る。段6（顔の赤みの抑え）→ 段7（顔ガード）→ 必要なら段2〜6を再実行 → 段8 | 正本の参照実装として使う。製品コードではない |
| GPU プレビュー [`StageClearGpu.kt`](../app/src/main/java/dev/cinematic/p0/gpu/StageClearGpu.kt) | `finish.render(mist, strength, faceMask = null)`。`require(current.faceCutFactor == 1.0) { "Phase 0 does not implement face cut" }` | プレビュー寸法の R32F マスク texture を渡す。face cut の GPU 実装（顔の p90 判定と段2〜6の再実行）が必要 |
| GPU 仕上げ [`StageClearFinishGpu`](../app/src/main/java/dev/cinematic/p0/gpu/look/StageClearFinishGpu.kt) | `faceMask: GpuTexture?`（R32F）を受け取れる。`require(faceCutFactor == 1.0) { "GPU face cut is not implemented" }` | 同上 |
| GPU 保存 [`GpuExportRenderer`](../app/src/main/java/dev/cinematic/p0/gpu/export/GpuExportRenderer.kt) | `skin_chroma_cap.frag` に `u_hasFaceMask = 0` を固定で渡している | 帯ごとの処理なので、原寸の R32F マスク（24MP で約96MiB）は置かない。§3.3 |
| 公開の検査 [`CompletedRender.requirePublishable`](../app/src/main/java/dev/cinematic/p0/rawcapture/RenderedJpeg.kt) | 本番 JPEG は `VERIFIED_FACES` / `VERIFIED_NONE` と `SUPPORTED` の露出を要求する。マスクとの整合（`VERIFIED_NONE` ならマスクは全部0、`VERIFIED_FACES` ならマスクに 0.5 を超える画素が要る）の検査は、本番の保存経路ではなく、縮小試験の生成器（`JpegGeneration.kt` の `JpegControls`）の完成用分岐の検査 `JpegControls.validate` にだけあった（同じ生成器の試験側の検査 `JpegControls.validateTrial` は `NOT_RUN` と全0のマスクを要求するもので、この整合検査ではない）。生成器の削除（2026-12-07）とともに両検査とも無くなった。`requirePublishable` にはマスク整合の検査は元々無く、描画契約・結果種別の照合のほかは顔状態と露出だけを検査する | §5 の状態をそのまま渡す。検出の失敗を `VERIFIED_NONE` に読み替えない |
| 判定値 [`StageClearDecisions`](../app/src/main/java/dev/cinematic/p0/raw/StageClearDecisions.kt) | `faceCutFactor` と `faceCutMistAutoStrength` を写真単位で持つ（"The preview owner scopes these values to a photograph"）。`faceCutFactor < 1` のとき `faceCutMistAutoStrength` は必須（欠けると生成できない） | §4.4 で保存側の上書き値として使う。ガードが発動した場合は `faceCutFactor` と減光後の Mist 自動強度（`faceCutMistAutoStrength`）を **対で** 渡す（片方だけでは一致を担保できない。§4.4） |
| 定数 [`StageClearV1`](../app/src/main/java/dev/cinematic/p0/gpu/constants/StageClearV1.kt) | `FACE_LIMIT = 0.9`、`MAX_CUT_EV = 0.7`（PC から自動生成） | 変更しない |

face cut の GPU 実装は Stage Clear 側の作業です。#589 では「別 Issue」とされていますが、その Issue 番号はこの文書の作成時点で特定できていません（U7）。顔検出側はマスクと状態を渡すところまでを担い、Stage Clear 側はマスクを受け取って face cut まで処理する、という分担を接続の契約とします。

### 3.3 原寸保存でのマスク

- 原寸の帯処理では、マスクを texture で持たず、最大6個の楕円パラメータ（§2.4 で対象ラスタへ写したもの）を uniform で渡し、シェーダーで画素ごとに[顔保護マスク](../specs/develop/spec.md#顔保護マスク旧028の集約)の式と同じ式で計算する案を推奨します。メモリが帯の大きさに依存せず、原寸マスクの予算（書き出し 192MiB 以下、[GPU_ENGINE §4.3](GPU_ENGINE.md)）を使わずに済みます。
- 必要な検証：同じラスタ上で、Kotlin の `fromBoxes` とシェーダーの解析式が一致すること（既存の 2e-6 境界。[顔保護マスク](../specs/develop/spec.md#顔保護マスク旧028の集約)の PC 照合と同じ基準に合わせる）。プレビュー寸法では texture 方式、原寸では解析式方式になるので、両者の一致を合成テストで固定します。
- `fromBoxes` の上限（1024・64候補）は診断用の明示上限で、原寸への対応を証明するものではありません（[tools/raw_baseline/README](../tools/raw_baseline/README.md)）。原寸側に上限を広げるかどうかは実装時に決めます。

## 4. 顔測光 → 中央上位3% のフォールバックと白飛びガードの適用順序

### 4.1 順序（推奨案）

| 順 | 工程 | 解像度・回数 | 既存の対応 |
|---|---|---|---|
| 1 | 顔検出 → `FaceAnalysisResult` | 検出入力（長辺 L）・写真ごとに1回 | 新規 |
| 2 | **base EV の決定**：`VERIFIED_FACES` で測光に使える顔があれば顔測光、`VERIFIED_NONE` なら中央 p97、それ以外（未実行・失敗・未準備）は中央 p97 だけれど状態は未検証のまま（§5） | 線形 AS_SHOT・写真ごとに1回 | 中央 p97 = `R7PreviewInputs`（`exposureFromLuminance`） |
| 3 | 手動 EV を加算：`ev = baseEv + adjustments.exposureEv` | 編集値ごと | `StageClearGpu.kt`・`Original24Attempt` の既存式 |
| 4 | R7 の土台：`gain = 2^(ev + BRIGHTNESS_EV + FOUNDATION_EV)` | 描画ごと | `R7Gpu` / `GpuExportRenderer` |
| 5 | にじみ → アイコニック層 → 顔の赤みの抑え（段1〜6） | 描画ごと | Stage Clear 段1〜6 |
| 6 | **白飛びガード**：顔（マスク > .5 が50画素以上）の表示輝度 p90 が 0.90 を超えたら、glowed 像を最大 0.7EV 暗くして段2〜6をやり直す | 描画ごと（保存は §4.4） | `face_cut`（[r10i_highlights.py](../tools/raw_baseline/r10i_highlights.py)）・015 FR-004 |
| 7 | ハイライトのなだらかさ（段8） | 描画ごと | `shoulder` |

### 4.2 二重補正を避ける規則

1. **ガードの減光を base EV に戻さない。** ガードの係数で顔測光をやり直したり、繰り返したりしません（[tools/raw_baseline/README](../tools/raw_baseline/README.md)「顔測光値やR7へこの減光を戻して再測光・反復しない」）。
2. **顔測光はガードの結果を見ない。** 顔測光は工程2で線形入力だけから1回決めます。ガードは工程6で、そのときの描画結果に対して毎回判定します。
3. **手動 EV は base EV に足すだけ。** 手動 EV が変わったら工程6のガードは判定し直します（画像が変わるため）が、base EV は変えません。
4. **ガードは安全装置、顔測光が主。** 顔測光の目標輝度は「通常の顔では工程6の閾値（表示値 0.90 の p90）にかからない」水準で決めます。ガードが日常的に働くなら、それは目標輝度の設定が高すぎるという合図であり、ガードの方を緩めて対処しません。目標輝度は J1 の暫定式（§4.3）で開始し、実物確認を踏まえて調整します。
5. **内訳を別々に記録する。** `baseEvSource`（FACE / CENTRAL_P97）、`baseEv`、`manualEv`、`guardEv = log2(faceCutFactor)` を別の値として残します（#79 の評価計画「baseEV・手動EV・guard EVの二重加算を確認」）。
6. ガードの減光は顔だけでなく glowed 像全体にかかります（PC と同じ）。顔だけ暗くする変更は Stage Clear の版の変更なので、この設計では扱いません（[015 spec](../specs/015-stage-clear-android/spec.md)「顔ごとの判定等の変更は将来の版として検討する」）。

### 4.3 顔測光の式（暫定式で始めることを決定済み、§9 J1）

- PC の第8回（[`r8_face.py`](../tools/raw_baseline/r8_face.py)、[`r8_exposure.py`](../tools/raw_baseline/r8_exposure.py)）は、本人の編集の顔の明るさを予測できるかを調べた診断です。README にも「顔の集約方法・percentile・目標輝度は未決で、PCの暫定fitを完成仕様として移植しない」とあります。この方針は維持し、PC の暫定 fit は製品の式として移植しません。
- **決定した開始形**：中央 p97 と同じ変換式を顔領域の統計に当てはめる暫定式で始め、後から実測に基づいて調整します。差し込み口は `FaceMetering.baseEv(linearInput, meteringRegion): Double`（仮称）で、入力は工程2の線形 AS_SHOT、出力の範囲は中央 p97 と同じ `[-3, 6] − E2` に揃えます。既存の測光との差分が顔領域の統計だけに限定されるため、ガードとの関係も既存の閾値で評価できます。
- 式は版管理します（束縛キーに顔測光の版を含む、§5.3）。後から調整しても、残した結果との取り違えは起きません。本人の写真の利用許可や追加の測定は、暫定式で始める前提にしません。
- 目標輝度は §4.2 の規則4どおり、白飛びガードの閾値（表示値 0.90 の p90）にかからない水準で決め、ガードが日常的に働く場合は目標輝度が高すぎる合図として扱います。
- 残る詳細：測光に使う顔をどう選ぶか（最大の顔か、中央に近い顔か、複数の合算か。2026-12-01 の閾値決定の未確認事項1）と、統計・目標輝度の調整値は、暫定式の実物確認を踏まえて決めます。顔の選択規則はマスク用の上位6枠（§3.1）とは別の規則にしてよいものとします。

### 4.4 プレビューと保存の一致

- base EV：プレビュー（`StageClearPreviewInput.analyze`）と保存（`Original24Attempt`）は、どちらも長辺1024程度の縮小から測ります。ただし、プレビューの寸法（786,432画素の上限あり）と保存側の `outW` / `outH` が常に同じになるかは未確認です（U4）。顔測光でも同じ問題が起きるので、「同じ写真なら同じ base EV」を保証するために、**base EV は `FaceAnalysisResult` と一緒に写真単位で1回決めて、両方の経路で使い回す** 案を推奨します。
- ガード：50画素の閾値と p90 は解像度に依存します（015 spec「縮小後にfaces > .5が50画素未満なら減光しない」）。原寸の帯処理では写真全体の p90 を直接求められない（場の境界になる）ため、**固定の解析解像度で `faceCutFactor` を求め、保存では `faceCutFactorOverride` として渡す** 案を推奨します（`StageClearProtections.finish` にすでに上書きの引数があります）。編集値をまたいで使い回すと近似になる点は既存の注記どおりで、保存のときは最終の編集値で求め直します。
- ガードの受け渡しは Mist 判定と対にします（独立レビューでの指摘を受けて追加）。参照実装 `StageClearLook.renderFromGlowed`（testSupport）は、初回の描画と減光後の再描画で別々の Mist 自動強度を使い、`StageClearDecisions` も `faceCutFactor < 1` のとき `faceCutMistAutoStrength`（減光後の強度）を必須としています。既存の単体テストでも、初回の強度を再描画へ流用すると画素が変わることが確認されています。したがって接続契約は、固定の解析側で求めた `faceCutFactor` と、初回・減光後それぞれの Mist 自動強度を保存側へ渡すことまで含めます。`faceCutFactorOverride` だけの共有では、プレビューと保存の一致は担保しません。

## 5. 未検出・失敗を成功に補完しない扱い

### 5.1 状態

| 解析状態（仮称） | 意味 | `RenderedFaceState` への写像 | マスク | base EV |
|---|---|---|---|---|
| VERIFIED_FACES | 検出器が成功し、採用条件を満たす顔が1件以上ある | `VERIFIED_FACES` | 枠から作る | 顔測光（測光に使える顔が無いときは中央 p97、`baseEvSource` に記録） |
| VERIFIED_NONE | 検出器が成功し、採用条件を満たす顔が0件 | `VERIFIED_NONE` | 全部0 | 中央 p97 |
| NOT_READY | Play 版でモデルが未取得のため実行していない | `NOT_RUN` | 全部0（保護なし） | 中央 p97（未検証） |
| FAILED | 初期化失敗・SDK 例外・入力変換の失敗 | `FAILED` | 全部0（保護なし） | 中央 p97（未検証） |
| CANCELLED | 取消・写真切替・寿命の終了 | 保存しない（次の解析で NOT_RUN からやり直す） | — | — |
| NOT_RUN | まだ実行していない | `NOT_RUN` | 全部0（保護なし） | 中央 p97（未検証） |

### 5.2 規則

1. **空の結果を顔なしに読み替えない。** SDK が空のリストを返しても、モデルの利用可否の確認（Play 版）と例外の有無を確かめるまでは VERIFIED_NONE にしません。PR #406 の `DetectorFactory`（Play 版）は "Never interpret a missing dynamic model as a successful empty detection." として、先に `ModuleInstall.areModulesAvailable` を確認しています。
2. **0 のマスクから状態を推測しない。** 状態はマスクとは別のフィールドで持ちます（[顔保護マスク](../specs/develop/spec.md#顔保護マスク旧028の集約)、[015 preview-inputs](../specs/015-stage-clear-android/preview-inputs.md) PI-FR-004）。
3. **露出のフォールバックと顔の状態は別物。** 未実行・失敗のときに中央 p97 で表示するのは、表示を続けるための既存の動作です。顔の状態は `NOT_RUN` / `FAILED` のまま残し、`VERIFIED_NONE` にはしません。
4. **本番の公開は既存の検査で止まる（決定済み、§9 J2）。** `CompletedRender.requirePublishable` は `VERIFIED_FACES` / `VERIFIED_NONE` 以外を拒否します（決定時に参照した `JpegControls.validate` は縮小試験の経路とともに 2026-12-07 に削除済み）。この現行の検査を維持し、検出が失敗・未準備のときは本番保存を止めて再試行を案内します。「顔保護なし」の試験品質として保存する案と、自動現像だけ保留する案は現時点では採用しません。なお Play 版の NOT_READY は日常的に頻発するものではなく、インストール後から初回モデルダウンロード完了までの初期ウィンドウ等に限られます（§7、§9 J2）。製品側では初回起動時に `ModuleInstallClient` で明示的にダウンロードを要求し案内を出すことで、初期ウィンドウ自体を小さくできます（実装上の手当てとして別途扱います）。
5. **自動では再試行しない。** 失敗は表示し、次に写真を開いたときか、利用者が明示的に再試行したときにやり直します。失敗した要求でループしません（GPU の context 喪失時の既存方針と同じ）。
6. 小さすぎる顔などで採用条件から外れた枠は、検出数と別に件数を記録します。全部外れた場合は VERIFIED_NONE ですが、「検出器が何かを返した」ことは診断のために残します。

### 5.3 束縛キー（古い結果を捨てる）

`FaceAnalysisResult` には次を束縛し、どれかが一致しなければ捨てて NOT_RUN として扱います。

- 原本の fingerprint（`SharedOriginalReference.fingerprint`）
- `Original24PreflightGeometry`（raw 寸法・crop・向き・出力寸法）とラスタの scope（`PreviewRasterMode.FULL`）
- 検出入力の版（L・縮小方法・表示変換、§2.2）
- 検出器の識別子（方式 Play/bundled・SDK の版・FAST/ACCURATE・minFaceSize・tracking なし）。PR #406 の識別子の形（例 `mlkit-play-17.1.0-FAST-min0.1-no-tracking`）を参考にします
- 採用条件・顔測光の版（§4.3）

### 5.4 結果を保存するかどうか（P2 を決定済み、§9 J4）

- Play 版はモデルがアプリの更新とは無関係に更新され得るため、同じ写真でも時期によって枠が変わる可能性があります（モデルの版を取得できるかは未確認、U2）。プレビューで見た顔保護と後日の再保存の顔保護が食い違うと、同じ編集記録から違う結果が出ます。
- **決定：P2 を採用します。** 枠・状態・束縛キーを編集記録と一緒に残し、保存・再保存は残した結果を使います。自動では再検出しません（保存結果の再現性の担保）。
- **編集時の任意再検出**：編集画面で利用者が明示的に操作した場合に限り再検出でき、実行したらその結果（枠・状態・束縛キー）を残した結果として差し替えます。用途は、Play 版モデルの外部更新後に結果を取り直したい場合や、残した結果に疑問がある場合の手当てです。
- P2 は製品の保存契約（storage spec）の変更を伴います。保存データの増加量は実装段階で実測して確認します。案 P1（結果を残さず毎回検出）は採用しません。

## 6. 撮影時 AE の顔優先・Camera2 顔統計（当面は C0 と決定済み、§9 J3）

現像時の測光（§4）とは **別系統** です。撮影時 AE の変更は RAW の露出そのものを変えるので、後から取り消せません。現像時の顔測光は原本を変えません。この違いがあるため、採否は分けて判断します。決定は「現像時の顔測光を先に入れ、撮影時 AE は後で判断する（当面 C0）」です。C1〜C3 の採否は、実機の能力確認を材料に後続の検討で改めて扱います。

### 6.1 選択肢

| 案 | 内容 | 影響の範囲 |
|---|---|---|
| C0 | 撮影時には何もしない（現像時だけ） | 変更なし |
| C1 | Camera2 の顔統計を観測するだけ：`STATISTICS_FACE_DETECT_MODE`（SIMPLE 等）を `Camera2Interop.Extender` で要求し、既存の session capture callback で `STATISTICS_FACES` を記録する。現像時の検出の代わりにはしない | 撮影要求の追加。フレームレート・消費電力への影響は未確認 |
| C2 | AUTO 露出のときに `CONTROL_SCENE_MODE_FACE_PRIORITY`（`CONTROL_MODE_USE_SCENE_MODE`）を使う | 撮影する RAW の露出が変わる。手動露出・ロック・既存の露出 policy との関係を整理する必要がある |
| C3 | アプリで顔の範囲を `CONTROL_AE_REGIONS` に設定する | 検出用の入力（ImageAnalysis 等）が別途必要。撮影との競合が増える |

### 6.2 実物と出典で分かっていること

- CameraProbe は撮影の値を `Camera2Interop` で設定しています（`CONTROL_AE_MODE`、`SENSOR_SENSITIVITY` など）。capture callback は観測だけで、顔検出モード・scene mode は未設定です（§1.1）。
- FACE_PRIORITY は、能力があれば 3A に顔情報を使い、統計を OFF にしていても働き得ます。そのため「bbox が取れた」ことは「AE が顔を使った」証拠になりません（[tools/raw_baseline/README](../tools/raw_baseline/README.md)、出典 [CONTROL_SCENE_MODE_FACE_PRIORITY](https://developer.android.com/reference/android/hardware/camera2/CameraMetadata#CONTROL_SCENE_MODE_FACE_PRIORITY)）。
- Camera2 の顔の座標はセンサーの active array を基準とした座標です。DNG の crop・向き・歪み補正・zoom と表示枠を同じものとして扱えず、外部 DNG には使えません（同 README、出典 [STATISTICS_FACES](https://developer.android.com/reference/android/hardware/camera2/CaptureResult#STATISTICS_FACES)）。
- 手動露出（AE OFF）のときは、C2 は露出に効きません。撮影時の顔優先が意味を持つのは AUTO のときだけです。
- 検出枠を無条件に union して誤検出を増やす融合は採用しない、という方針が #79（2026-11-14）で示されています。

### 6.3 未確認事項（§6 に固有）

- Pixel 9a の `STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES` と `STATISTICS_INFO_MAX_FACE_COUNT`、FACE_PRIORITY を含む `CONTROL_AVAILABLE_SCENE_MODES`（CameraProbe の能力報告に無いため未取得）。
- 顔統計を要求したときのフレームレート・撮影応答・消費電力への影響。
- CameraX の版：constitution と [tools/raw_baseline/README](../tools/raw_baseline/README.md) には「CameraX 1.6.2 固定」とある一方、[`app/build.gradle.kts`](../app/build.gradle.kts) は `cameraX = "1.7.0"` です。`Camera2Interop` で要求を足すときの前提になるので、どちらが現在の合意か確認が必要です（U6）。
- 撮影時の統計を現像時の結果とどう対応付けるか（どのフレームの、どの座標変換か）。

### 6.4 決定とその根拠（§9 J3）

- 決定：現像時の顔測光（§4）を先に入れ、撮影時 AE は後で判断します。当面は C0（撮影時には何もしない）です。現像時の顔測光が入れば撮影時 AE の必要性自体が下がる可能性があり、先に必要性を見極める方が、取り消せない RAW 露出の変更や未確認の影響（フレームレート・消費電力）を抱える C1〜C3 より順序が正しいためです。
- C1 は撮影結果を変えないので、評価のための観測として始めやすい案です。ただし、現像時の結果の代わりにも補完にも使わない、という条件付きです。
- C2・C3 は撮影する RAW を変えるので、実機での照明条件別の撮影比較（本人の許可が必要）なしには判断できません。
- C1〜C3 の採否は、実機の Camera2 能力（顔検出モード・最大顔数・scene modes）の取得と、顔統計を要求した際の影響実測を材料に、後続の検討で改めて判断します。

## 7. 方式の確定後に分かれる点

| 論点 | Play 版（unbundled） | bundled |
|---|---|---|
| 依存（PR #406 の評価構成で使った版） | `com.google.android.gms:play-services-mlkit-face-detection:17.1.0` ＋ `play-services-base:18.11.1` | `com.google.mlkit:face-detection:16.1.7` |
| モデルの利用可否 | `ModuleInstall` で確認する。NOT_READY 状態と、取得の要求をいつ出すかの規則が要る。NOT_READY が生じるのは主にインストール後から初回ダウンロード完了までの初期ウィンドウ（ダウンロードに1回だけ通信が必要。サイドロード配布ではインストール時ダウンロードの仕組みが効かず、初回の検出実行時に取得される）、Google Play services の無い端末、Play services のデータ消去後の再取得までに限られ、日常的に頻発するものではない。いったん取得が完了すれば検出は完全にオフラインで動作し、定常状態では bundled と差異はない | 確認の段階は不要。初期化の失敗は FAILED |
| 初回オフライン | モデル取得前（初期ウィンドウ）は実行できない（NOT_READY）。サイドロード配布での取得の挙動は試行確認で見る | 実行できる（無通信を保証するわけではない） |
| 結果の再現性 | モデルが外部で更新され得る → §5.4 の P2（結果を残す）を採用済み。編集時の任意再検出で取り直しも可能 | アプリの版でモデルが固定される |
| 束縛キーの検出器識別子 | SDK の版に加えて、モデルの版が取れるか（U2） | SDK の版で足りる |
| UI の文言 | 「顔検出の準備中」などの未準備表示が要る | 不要 |

両方式に共通する設計は、`FaceDetectorOptions`（landmark・contour・classification は NONE、tracking なし）、`InputImage.fromBitmap(bitmap, 0)`、完了を待ってからの解放、`close()`、§1〜§5 のすべてです。FAST / ACCURATE と minFaceSize は束縛キーの値が変わるだけで、構造は同じです。

## 8. 目的への効き方

達成条件：Issue #589 の 1〜5 が設計として記録され、目的対比を含むレビューを通過すること。

### 8.1 この設計で達成すること

| # | 設計で決めたこと | 根拠にした実物 |
|---|---|---|
| 1 | 検出器は CameraProbe ではなく写真ごとの初回解析に置く。SDK クライアントはプロセスに1つ、推論は同時に1件、完了を待ってから解放、trim20 で close | `StageClearGpu.openPhoto`、`Original24Attempt`、`CameraProbe` の bind と callback |
| 2 | 基準座標系は「crop の後に向きを適用した可視ラスタ」の正規化座標。検出入力は線形ラスタからの BOX 縮小と検出専用の表示変換で作る。埋め込み JPEG は使わない。丸め規則を固定する | `Original24PreflightGeometry`、`Original24PreviewSession`、dng-input.md |
| 3 | マスクは既存の `FaceMask` と `fromBoxes`（PC の face_area と同じ）。Stage Clear 側の接続点6か所と、GPU の face cut が未実装であることを特定した。原寸は解析式で計算する案 | `StageClearGpu`、`StageClearFinishGpu`、`GpuExportRenderer`、`JpegControls`、`StageClearDecisions` |
| 4 | 顔測光 → 手動 EV → R7 → 段1〜6 → ガード → 段8 の順。ガードは base EV に戻さず、内訳を別々に記録する。保存は写真単位の base EV と、ガード係数と Mist 判定（初回・減光後）の上書きで一致させる | `stage_clear.py`、`r10i_highlights.face_cut`、`StageClearProtections.finish`、`StageClearDecisions`、`StageClearLook.renderFromGlowed` |
| 5 | 解析状態6つと `RenderedFaceState` への写像、空の結果・0 のマスクを顔なしにしない規則、束縛キー | `RenderedFaceState`、`JpegControls.validate`、PR #406 の Play 版 `DetectorFactory` |
| 6 | 撮影時の選択肢 C0〜C3、分かっていること、未確認事項と、当面 C0 とする決定（C1〜C3 は後続の検討） | `CameraProbe`、README の #79 節 |

定量的な効き方：この段階はコード変更0行の設計文書です。目的は「実装へ進める設計がそろうこと」で、行数や性能の改善は目的に含めません。

### 8.2 この段階では達成しないこと

- J1〜J5 の決定自体は §9 に記録済みですが、決定の実装は含みません。顔測光の式の詳細（顔の選択規則、統計・目標輝度の調整値）の確定も、暫定式の実物確認の後になります。
- Play 版 / bundled、FAST / ACCURATE、L・minFaceSize の確定（試行確認の結論待ち）。
- 実装（`FaceDetectorOwner` などの新設、GPU の face cut、原寸マスクのシェーダー）、依存の追加、Living Spec の更新。
- #79 の受け入れ基準（同じ原本で PC と同等に顔の処理がかかることの比較、照明条件別の本人確認）。どちらも実装と評価の後になります。
- 実写での精度・速度・メモリ・熱の確認。

## 9. 判断材料パックと決定（J1〜J5 はすべて決定済み、2026-12-02）

### J1. 顔測光の式と、それを決める方法

- 選択肢：(a) 中央 p97 と同じ変換式（`−.13 − .83·log2(p)`）を顔の領域の統計に当てはめる暫定式で始め後で調整する、(b) 本人の編集との対応から式を合わせる（PC の第8回の方法。本人の写真の利用許可が必要）、(c) 目標輝度だけ本人が見た目で決め統計は実装側が選ぶ。
- **決定：(a) 暫定式で始める**（§4.3）。根拠：第8回は診断の結果で製品の式ではありません（README）。暗い部屋の Pixel 素材は中央 p97 だと明るく持ち上がり照明の色が淡くなります（[014 handoff](../specs/014-stage-clear-v1/handoff.md)）。暫定式なら既存の測光との差分が顔領域の統計だけに限定され、§4.2 の規則4（目標輝度とガードの閾値の関係）も既存の閾値で評価できます。式は版管理されるため、後から実測に基づいて調整しても結果の取り違えが起きません。
- 残る未確認：顔の統計と目標輝度の妥当性、複数の顔から測光に使う顔を選ぶ規則。暫定式の実物確認を踏まえて調整します。

### J2. 検出が失敗・未準備のときの本番保存・自動現像

- 選択肢：(a) 本番保存を止め再試行を案内する（`JpegControls.validate` の現状のまま）、(b) 「顔保護なし」の試験品質として保存できるようにする（新しい保存種別が要る）、(c) 自動現像だけ保留し写真を開いたときに再試行する。
- **前提の訂正**：当初は「Play 版では NOT_READY が日常的に起こり得る」としていましたが、これは過大な表現でした。公式ドキュメントで確認した実態は §7 のとおりで、NOT_READY はインストール後から初回ダウンロード完了までの初期ウィンドウ等に限られ、取得完了後は完全にオフラインで動作し定常状態では bundled と差異がありません。判断の対象は「日常的な頻発への対処」ではなく「初期ウィンドウ中に撮影・保存した場合の扱い」です。
- **決定：(a) 本番保存を止め、再試行を案内する（現行の検査のまま）**（§5.2 の規則4）。根拠：未検証を成功に読み替えて顔保護のない本番 JPEG を無表示で出す (b) は、この設計の達成条件（未検出・失敗を成功に補完しない）と矛盾し、保存種別の追加（保存契約の変更）も伴います。(a) の代償は初期ウィンドウに限られ、定常状態の利用には影響しません。
- 残る条件：NOT_READY の継続時間が端末試行の実測で長いと分かった場合は、その時点で (c) を改めて判断します。頻度と継続時間の実測は試行確認の結論待ちです。

### J3. 撮影時 AE の顔優先・Camera2 顔統計（§6）

- 選択肢：C0〜C3（§6.1）。
- **決定：現像時の顔測光を先に入れ、撮影時 AE は後で判断する（当面 C0）**（§6.4）。C1〜C3 の採否は、実機の能力確認を材料に後続の検討で改めて扱います。
- 根拠と未確認事項：§6.2・§6.3。

### J4. 検出結果を編集記録と一緒に残すか（§5.4）

- 選択肢：P1（残さず毎回検出）、P2（残して再保存でも使う）。
- **決定：P2 を採用する。あわせて、編集画面で利用者が明示的に操作した場合に限り再検出でき、実行時はその結果を残した結果として差し替える機能を付けます**（§5.4）。
- 根拠：Play 版ではモデルが外部で更新され得ます。P2 は保存の契約（[storage spec](../specs/storage/spec.md)）の変更になりますが、保存結果の再現性は保存契約の核であり、モデルの外部更新で再保存の結果が変わる P1 は、プレビューと保存の一致を取る設計全体と整合しません。
- 未確認：Play 版でモデルの版を取得できるか（U2）。保存データの増加量は実装段階で実測します。

### J5. Stage Clear モードの「顔保護なし」表示

- 現状：develop spec では、「顔保護なし」のチップは Stage Clear のときに非表示です（「チップ非表示だけで顔保護が実装済みとは判断しない」）。
- 選択肢：(a) 顔の状態が VERIFIED 以外のときは Stage Clear でも表示する、(b) 現状のまま。
- **決定：(b) 現状のまま（Stage Clear では非表示）**。チップ表示は既存の develop spec のルール（手動・縮小試験では表示、Stage Clear では非表示）に揃えます。§5 の解析状態はマスクとは別に保持されるため、表示しないことは状態を持たないこととは別です。

## 10. 未確認事項

| ID | 内容 | 調べた範囲 |
|---|---|---|
| U1 | ML Kit 向けの検出入力の露出正規化（暗所の顔での効果） | `r8_face.py` は Haar 用の診断 |
| U2 | Play 版でモデルの版を取得できるか | PR #406 の識別子は SDK の版だけ |
| U3 | 前面カメラ・反転を含む向きの実データでの扱い | 向きの適用は LibRaw 任せ。実データでは未確認 |
| U4 | プレビュー入力の寸法（`Original24PreviewSession` の `selectSize`、既定は `GpuPreviewInputSize` による選択）と保存の解析寸法（`Original24Attempt` の `outW` / `outH`）が常に一致するか | 2つのコードの式が別々 |
| U5 | 検出器のメモリ（ピーク PSS 増分 ≤60MB の閾値に対して）と、保存側で検出器を共有するか別にするか | 未測定 |
| U6 | CameraX の現在の合意の版（1.6.2 か 1.7.0 か） | constitution・README と `app/build.gradle.kts` が食い違っている |
| U7 | Stage Clear 側の face cut の GPU 実装を受け持つ Issue | #589 本文は「別 Issue」とだけ書いている |
| U8 | `tools/face-evaluation` は Draft PR #406 にだけあり、main には無い | PR の head（`9ca6cf22`）を読み取りで参照した |
| U9 | ML Kit の公式の入力の目安（顔 100×100 画素以上など）を最新の SDK で確認すること | README の 2026-11-12 時点の参照のみ |

## 11. Living Spec への反映候補（この PR では specs を編集しない）

- [develop spec](../specs/develop/spec.md)：顔の解析状態（§5.1）と、Stage Clear での「顔保護なし」表示（J5 の結果）。顔測光が入った後の露出の説明（base EV の出どころ）。
- [storage spec](../specs/storage/spec.md)：本番保存に VERIFIED の顔の状態が要ること（現状のコードの検査を契約として明記）、J2・J4 の結果。
- [capture spec](../specs/capture/spec.md)：J3 で C1〜C3 のどれかを採用した場合だけ。
- [diagnostics spec](../specs/diagnostics/spec.md)：検出器の識別子・状態・内訳（baseEvSource / guardEv）の表示を診断に出す場合。
