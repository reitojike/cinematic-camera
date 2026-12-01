# Cinematic Camera

ライブパフォーマンスの静止画・動画を最優先に、風景やポートレートでも映画的な色と構図を楽しむ Android アプリ（Pixel 9a で確認、最低対応 Android 13 / API 33）です。
個人用の内部リリースとして [GitHub Releases](https://github.com/reitojike/cinematic-camera/releases) で配布しています。現在の製品契約と未採用の範囲は [Living Spec](specs/README.md) を参照してください。

## 機能の概要

現行の製品契約に基づく主要領域は次のとおりです（未採用・実験中の経路は含めません。設定・診断・共通メッセージを含む詳細は [Living Spec](specs/README.md) を参照してください）。

- **[撮影](specs/capture/spec.md)**: CameraX による STILL（静止画・RAW/JPEG）／CINE（動画）の切替と、ISO・シャッター速度・EV・WB の手動制御、AF/MF の切替と手動フォーカス。
- **[カメラロール・DNG 取り込み](specs/library/spec.md)**: MediaStore 上の画像・RAW・動画の日付別一覧（種類・フォルダ絞り込み、部分アクセス対応）と、ローカル DNG の選択・共有領域への取り込み。
- **[現像・編集](specs/develop/spec.md)**: GPU 経路による手動試験現像（`MANUAL_TRIAL`、完成品質の自動 FULL 現像とは別）のプレビュー（最大 1024px）と、強さ・相対色温度・明るさの調整および撮影時 WB の RAW 基準表示との比較。
- **[保存](specs/storage/spec.md)**: DNG 原本の非破壊保全と編集情報の分離保持、および Foreground Service を用いた対応 DNG に対する手動の原寸試験 JPEG 保存と原本・公開結果の再照合。

## 現在の状態と配布

- 最新の配布版と変更内容は [release-notes/](release-notes/) および [GitHub Releases](https://github.com/reitojike/cinematic-camera/releases) を参照してください（特定の版番号はここへ直書きしません）。
- 配布版を利用する際は、対象タグ・ソース・APK の署名とハッシュを確認してください。新しい版の公開や端末へのインストールは個別承認が必要です。

## ビルド環境

版数の正本はビルド設定（[build.gradle.kts](build.gradle.kts)・[app/build.gradle.kts](app/build.gradle.kts)・[gradle-wrapper.properties](gradle/wrapper/gradle-wrapper.properties)）です。ここには環境構築に必要な最小限のみ記載します。

- Android SDK: `compileSdk` 37（minor 2 / API 37.2）、`minSdk` 33、`targetSdk` 37（`app/build.gradle.kts`）。CI では Build Tools 36.0.0 を使用（[Android CI](.github/workflows/android.yml)）。
- ネイティブビルド（LibRaw ビルドに必要）: NDK 29.0.14206865、CMake 3.22.1（`app/build.gradle.kts`）。
- JDK / Gradle: JDK 17 以上（CI は JDK 25）、Gradle wrapper 9.9.3（`gradle/wrapper/gradle-wrapper.properties`）。
- 主要ツールチェーン・依存の現在値: AGP 9.5.3（組み込み Kotlin）＋ Compose compiler plugin 2.4.21（`build.gradle.kts`）、CameraX 1.7.0（core / camera2 / lifecycle / view / video、`app/build.gradle.kts`）。細かな依存版数はビルドファイルを参照してください。

Android SDK は Android Studio で選択するか、`ANDROID_HOME` または gitignore 対象の `local.properties` で指定します。

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug --no-daemon
```

Windows 環境では `.\gradlew.bat` を使用します。出力 APK は `app/build/outputs/apk/debug/app-debug.apk` です。

## 検証の層

検証は役割の異なる 3 層に分けて実施します。詳細な手順と境界は [運用・配布手順](docs/OPERATIONS.md) を参照してください。

1. **CI（GitHub Actions）**: [Android checks](.github/workflows/android.yml)（必須チェック `lint・unit・build`）で製品の lint・単体試験・ビルド、`rawprobe` の単体試験・ビルド、JNI 分離検査、Mesa 回帰を実行し、[ATD non-GPU experiment](.github/workflows/atd-experiment.yml)（必須チェック `ATD experiment (not GPU evidence)`）で非 GPU の合成計装試験を実行します。
2. **Mesa 基準比較**: CI の `mesa` ジョブで固定版 Mesa（llvmpipe）により全 90 条件を実行し、[docs/gpu-golden-baselines/](docs/gpu-golden-baselines/) の Mesa 基準と RGB8 完全一致を自動比較します（Android GPU や実機の代替ではありません）。
3. **GPU-A による確認**: GPU・ルック変更 PR の最終 clean head では GPU 対応 Android AVD（GPU-A）で既存 90 条件を再採取して基準画像と比較し（[docs/gpu-golden-baselines/README.md](docs/gpu-golden-baselines/README.md)）、配布前の必要回帰や予約済み AVD での保存回帰も手順に沿って実施します（[運用・配布手順](docs/OPERATIONS.md)）。最終的な実機確認は都度承認のうえ Pixel 9a で行います。

## 仕様・運用とマージ条件

- 現行仕様は [Living Spec](specs/README.md)、横断制約は [Constitution](.specify/memory/constitution.md)、リポジトリ全体の入口は [AGENTS.md](AGENTS.md) を参照してください。
- Living Spec と変更記録の分離運用（変更計画・採否・検証結果を関連する Issue / PR で追跡する運用）は [Spec Kit の運用](docs/SPEC_KIT.md) に従い、作業ブランチと Draft PR の運用は [運用・配布手順](docs/OPERATIONS.md) および [AGENTS.md](AGENTS.md) に従います。
- マージの条件は、最終 head の必須 CI 全成功、canonical `@codex review`、独立レビューの明示的 OK（指摘解消）、未解決会話 0 件、対象範囲のマージ許可です（詳細は [運用・配布手順](docs/OPERATIONS.md)）。

## docs の地図

`docs/` 配下の現行文書と基準データの一覧です。

### 運用・計画・仕様運用
- [docs/OPERATIONS.md](docs/OPERATIONS.md): PR・独立レビュー・main 保護・CI・固定署名 APK 配布・保存回帰の運用手順。
- [docs/cinematic-camera-roadmap-v4.md](docs/cinematic-camera-roadmap-v4.md): v0.1.x のロードマップと優先順位・守る条件。
- [docs/SPEC_KIT.md](docs/SPEC_KIT.md): GitHub Spec Kit の導入記録と、Living Spec・変更記録の分離運用。
- [docs/PUBLICATION_REVIEW.md](docs/PUBLICATION_REVIEW.md): パブリック公開前の検査範囲と、機微情報・成果物の公開境界。
- [docs/DEVELOP_UI_REFACTOR_INSTRUCTIONS.md](docs/DEVELOP_UI_REFACTOR_INSTRUCTIONS.md): アプリ共通メッセージ表示規則と GPU 一本化前提の画面整理指示書。

### 撮影・カメラロール・取り込み・保存の設計と契約
- [docs/CAPTURE_EXPOSURE_POLICY.md](docs/CAPTURE_EXPOSURE_POLICY.md): 通常 MANUAL 撮影の暫定 1 秒上限ポリシーの設計と検証入口。
- [docs/CAMERA_ROLL.md](docs/CAMERA_ROLL.md): カメラロールの問い合わせ・ページング・状態所有の設計と合成検証。
- [docs/DNG_IMPORT_CONTRACT.md](docs/DNG_IMPORT_CONTRACT.md): 外部ローカル DNG 取り込みの保護契約（SAF・共有領域コピー・取消復旧）。
- [docs/INITIAL_PREVIEW_INTEGRATION.md](docs/INITIAL_PREVIEW_INTEGRATION.md): 編集画面の初回案内表示と通常 GPU プレビュー接続の方針。
- [docs/PREVIEW_ORIGINAL_CHECKS.md](docs/PREVIEW_ORIGINAL_CHECKS.md): プレビュー時の原本照合の境界と変更検出の限界。
- [docs/DURABLE_GPU_CANCELLATION.md](docs/DURABLE_GPU_CANCELLATION.md): 通常 GPU 保存の確認済み取消証明（再起動後の明示再試行条件）。
- [docs/JPEG_RECONCILIATION.md](docs/JPEG_RECONCILIATION.md): 保存結果不明時の照合・復旧と別書き出しの接続契約。
- [docs/SAVE_TIMING.md](docs/SAVE_TIMING.md): 通常保存の工程時間記録（私有 TSV の形式・保持範囲・制約）。

### GPU エンジン・メモリ・回帰基準
- [docs/GPU_ENGINE.md](docs/GPU_ENGINE.md): OpenGL ES 3.2 GPU 描画エンジンの設計・GLSL 契約・定数配置・合成回帰の正本。
- [docs/GPU_EXPORT_PHASE2.md](docs/GPU_EXPORT_PHASE2.md): GPU 原寸書き出し Phase 2 および 24MP / SIGMA fp 対応の進行整理。
- [docs/GPU_EXPORT_SAVE_INTEGRATION.md](docs/GPU_EXPORT_SAVE_INTEGRATION.md): GPU 原寸保存の接続境界（専用 GL owner・失敗・明示再試行）。
- [docs/MEMORY_ADMISSION_REVIEW.md](docs/MEMORY_ADMISSION_REVIEW.md): GPU 入力のメモリ拒否表示と受付条件見直しの整理。
- [docs/gpu-golden-baselines/](docs/gpu-golden-baselines/): 採用中の GPU-A および Mesa（llvmpipe）90 条件回帰基準データと手動比較手順（[README](docs/gpu-golden-baselines/README.md)）。

### 試験環境・診断
- [docs/MANAGED_DEVICES.md](docs/MANAGED_DEVICES.md): Gradle Managed Devices（Pixel 9a API 37 / ATD）の固定構成と共有運用。
- [docs/AVD_READ_ONLY_BASELINES.md](docs/AVD_READ_ONLY_BASELINES.md): ローカル試験向け ATD スナップショット・GPU cold boot の read-only 共有運用。
- [docs/PREVIEW_DIAGNOSTICS.md](docs/PREVIEW_DIAGNOSTICS.md): GPU プレビューの診断ログと 1024px 再計算計測の入口・公開境界。
- [docs/PREVIEW_MEMORY_PROBE.md](docs/PREVIEW_MEMORY_PROBE.md): GPU 保存中の別写真入力・取消を確認する並行安全試験の実行手順。
- [docs/RAW_PROBE.md](docs/RAW_PROBE.md): 隔離パッケージ `rawprobe` による 12MP/24MP 合成 DNG デコード診断（debug 専用）。
- [docs/BASELINE_JPEG_PROBE.md](docs/BASELINE_JPEG_PROBE.md): AVD 専用 debug 診断で合成 DNG から基準 JPEG を生成・照合する手順。
