# GPU 原寸書き出しの検証と Phase 2（#286 / #276）

## 現在の計画（ロードマップ v2、2026-11-12）

本人共有の「cinematic-camera-roadmap-v2.md」を反映する。現行 main は #354 で通常 debug/release が GPU 既定、#349 の基準登録・マージと確認用12枚の除去は完了している。#350/#353 は完了、#352 は原因未解明。#345 の新 recipe に関する残件は #357 へ移管して追跡し、#345/#287 は閉鎖済み。移管を残件の実装完了と扱わない。

**24MP / SIGMA fp 対応を最優先**とし、#276 / #286 を既存計画の管理先として継続する。v0.1.0 の整理とは別ファイルなら並行し、同じファイルや AVD 枠が競合したら24MPを先にする。v0.1.0 は24MP完成を待たず、完成していれば含める。24MPが先に完成した場合は、その時点で dev.N 配布を本人へ都度確認する。

1（#101）と2（#260）は今すぐ並行して進め、3の上限撤廃は両方の結果を踏まえる。表の番号は作業の識別であり、1→2の直列依存を意味しない。

#357 は配布中 dev.1 の普段使いに影響するため、24MPの完了を待たず今すぐ並行する。#101・#260の診断とは分離し、GPUの24MP保存が保存状態コードに触れて競合する場合だけ24MPを優先して#357の競合部分を後に回す。確認済み取消後の設定変更と新世代保存を許すことが目標であり、公開状態不明・cleanup未確認は従来どおりHOLDを維持する。保存挙動が変わるため、マージ前に本人へ内容を提示して確認を受ける。

| 作業 | 作業と受入条件 |
| --- | --- |
| 1 | #101: LibRaw による SIGMA fp DNG の読取互換性を確認する。24MPの寸法対応、fp固有のdecode/色・向き・metadata、SAF取込み・権限・再読取は別々のACとして記録し、寸法が通るだけで互換性や取込み完了としない |
| 2 | #260: 写真を開く768MiB固定条件を、24MPと保存中の次写真表示を含む実測で見直す。根拠のないguard引下げをしない |
| 3 | 上記結果を踏まえ編集画面の12MP上限撤廃とGPUの24MP入力・プレビュー・帯保存を進める。機能・原本/保存データ影響を伴う適用は個別承認範囲を確認する |
| 4 | 本人のSIGMA fp実写による見た目確認、実機操作とdev.N配布はそれぞれ都度承認を得る |

GPUの128MiB/192MiBはtexture台帳だけの上限であり、CPU/native/driver RAM全体の安全性を保証しない。旧 #286 の24MP/256MiB案を現行製品契約とせず、予算の無断変更もしない。実機のメモリ確認は本人の都合と承認に合わせる。

#355 の共通黒化は未修正。実機使用で気になる事象があれば再調査・修正検討する。採用基準は既知現状の回帰比較であり、画質正常や黒化解消を意味しない。CPUとの参考差や旧速度目標の未達だけで止めず、原本変化、別写真混入、不正な資源解放、意図しない再試行、GPU帯/full不一致は停止して確認する。

### 過去の判断（測定時点の履歴）

以下の「追加24MP後回し」「#341再開」は当時の判断を保存したもの。現在の優先順位は上記v2とし、旧失敗や未実施結果は成功へ書き換えない。

2026-11-11の最新ユーザー判断は [#276](https://github.com/reitojike/cinematic-camera/issues/276#issuecomment-6809283080) に記録した。

- **Gate 2の合否はユーザーが実写を見て違和感がないかで決める。**
- CPUとの数値差（near-white count、Mist強度、最終8bit、分位点など）は参考記録であり、合否・停止条件にしない。
- 自動試験は、帯対全画面GPUの一致、shader compile、原本保護・再試行・資源解放を維持する。
- #341の結合試験はこの扱いで再開する。合成AVD・数値結果を実写のGate 2合格に読み替えない。
- 追加24MP試験は後回し。未実施の画像比較や実機確認を済んだ扱いにしない。

当時の通常CPU既定の記録は履歴として保持する。製品数式・処理閾値・192 MiBのexport texture予算は本計画で変更しない。
製品実装・GPU既定化・基準画像更新・実機操作の許可は別途必要。
参照: [#286](https://github.com/reitojike/cinematic-camera/issues/286)、[#338](https://github.com/reitojike/cinematic-camera/pull/338)、[#341](https://github.com/reitojike/cinematic-camera/pull/341)。
エンジンは `9e36037` の実装で、#338の `5bc474d` まで数式の変更はない。

## 判断の時系列

1. 当初はCPUとnear-white count完全一致、tone quantile差1e-4以内、最終8bit最大2・p99.9差1とOrton境目例外で判定した。
2. host 24MPでcount差2を記録し、当時の条件で停止。ユーザー判断で追加24MP条件を後回しにした。
3. AVD 1600×1200の既存全画面GPUでもcount差1が出た。ユーザーは閾値付近のfloat計算によるGPU共通の性質と判断し、
   countを診断記録、auto factor差≤0.005と最終8bitを判定に使う変更を承認した。
   記録: [#286](https://github.com/reitojike/cinematic-camera/issues/286#issuecomment-6809218781) / [#276](https://github.com/reitojike/cinematic-camera/issues/276#issuecomment-6809219806)。
4. **その後、上記「現在の判断」へ更新。** CPUとのauto factor・最終8bitを含め、数値差は参考記録とした。
   0.005や旧8bit上限を自動停止条件として残さない。旧測定値・旧条件での失敗は履歴として保持する。

## 保全した実測

### host 12MP: 4000×3000、64行と256行

実 `OriginalStageClear24` 対実 `GpuExportRenderer`、Mesa llvmpipe GLES 3.2。
既存 GREY / HDR_LIGHTS / SKIN / NOISE の4象限MIXED、strength=0.5、warmth=0、external EV=0。

- CPU near-white count = 3,191,683。GPU64行・256行とも同値。
- tone quantileのCPU最大差 = 1.0728836059570312e-6。
- 両帯の最終8bit全画素最大差1、旧Orton例外除外後最大差1、全画素p99.9=0。
- 旧Orton例外候補151 / 12,000,000画素 = 0.001258333%。Kotlin入力の境目±1e-5を使用し、p99.9には候補も含む。
- 64行対256行は全画素ビット一致。帯境界付近のCPU差も最大1。
- texture台帳peakは64行20,120,804 B、256行75,419,108 B。各6回走査、終了時台帳0。
- 当時の条件では合格。現在はCPU差を参考記録として扱う。大判全画面GPUはこの試験に含まない。
  実12MP DNG保存・実機速度・実機画質の証拠ではない。

### host 24MP: 6000×4000、64行のみ

同じMIXED / strength0.5 / warmth0 / EV0。

- CPU near-white count = **6,379,550**、GPU64行 = **6,379,548**。差2。
- tone quantileのCPU最大差 = 1.7285346984863281e-6。
- 当時のcount完全一致条件で停止。最終8bit判定、256行、全画面GPU、追加の編集条件は未実施。
- 24MP全画面GPUにも同差があるかは未測定。ユーザー判断と実測の有無を混同しない。
- `CompareLargeCpu.kt`、`large-cpu12.log`、`large-cpu-24-neutral.log` と入力生成条件を保全。
  ローカル検証ログ・生データ・個人環境パスはリポジトリへ追加しない。

### AVD 1600×1200: strength0、warmth0、EV0

#341 `2058c1f` の `GpuExportParityAndroidTest` は、CPU count334,133 / 全画面GPU334,132で旧条件に停止。
帯64/256と最終8bit判定に入る前だった。旧ログを保持し、CPU診断記録とGPU同士の自動判定を分けた新headで再開する。

## Phase 2 の24MP比較計画

24MPを最優先で進める際も、以下の既存比較手順と資源確認を再利用する。新たな数式oracleは作らない。

1. 同一の決定論的6000×4000 RGB入力、EV、正規化済みwarmth gains、strengthを固定する。
   入力全体/行のhash、source/GLSL版、GL vendor/renderer/versionを記録する。
2. 実OriginalStageClear24、既存#284全画面GPU、実export64/256行を順番に実行する。
   全画面GPUのメモリとGL上限を先に確認し、不足なら未実施とする。縮小・タイル代替を24MP全画面と呼ばず、製品192 MiB予算を上げない。
3. GLOWのnear-white判定前luminanceとmaskを捕捉し、count、不一致座標、閾値からの距離、RGB/luminance、帯端からの距離を記録する。
   全画面GPU対帯64/256の比較で帯版固有の差を確認する。CPU差だけでは停止しない。
4. tone quantiles、count、実auto factor、strengthを掛けた実amountを別々に記録する。
   auto開始境界・線形区間・飽和境界を含む合成入力で、差の意味を確認する。
5. 最終8bit最大差・p99.9、旧Orton例外候補割合/除外後最大差、帯境界と内部の差を参考記録する。
   CPUとの差をGate 2合否や自動停止に使わず、帯対全画面GPUの一致と資源解放等は自動判定する。
6. 実写のGate 2判断はユーザーに残す。意図した見た目変更や基準画像更新を診断結果だけで実施しない。

## 数値の意味（参考、受入閾値ではない）

現式は `auto = 1 - 0.5 * clamp((count / pixelCount - 0.01) / 0.025, 0, 1)`、`amount = auto * strength`。
線形域のauto差0.005はcount比率差0.00025、24MPなら約6,000画素差に相当する。
今回24MPの両countは飽和域なので式からauto=0.5、strength0.5ならamount=0.25となるが、これはcountからの計算であり未取得の最終8bit結果ではない。
飽和域ではcount差がautoに現れず、後段Orton境目や量子化で表示差が出ることもあるため、各値を分けて残す。

## GPU基準画像回帰の先行と移行

[#290](https://github.com/reitojike/cinematic-camera/issues/290) は、現行GPU出力を対象にAndroidで基準候補を生成・比較し、既定切替を待たず様子見期間と並行して進める。
基準の採用・意図した見た目変更・driver/AVD版変更に伴う再作成は、差の場所と大きさを示した本人の目視確認後に行う。差分を消す自動更新はしない。
GPU/ルック変更PRのマージ前とCPU経路の削除・リファクタリングの各PR前に手動実行する。D0で接続境界を設計し、CPU/診断整理・D1〜Dnの後にMesa全工程比較をCIへ移す。
来歴・環境・実行記録と承認の詳細は [GPUエンジン契約](GPU_ENGINE.md#gpu基準画像回帰-android先行とd0のmesa移行) を参照する。
先行試験当時の許可を製品変更へ広げない。現在のGPU既定化は#354、基準採用は#349で実施済み。GLSL正本化・CPU削除はロードマップv2とGPU_ENGINEの前提に従い、実機操作・配布・見た目/原本/保存データ影響は個別承認する。

このexport段階の参考値化は対象2試験に限定した。広範な旧CPU差の参考記録化は#290前段A、GPU基準画像の先行試験は別の変更として扱う。
旧試験のassert残存は移行範囲の差であり、CPU差をGate2条件へ戻すものではない。

## 大判の GPU 帯比較と台帳（#417、2026-12-02）

基点は `b65da1a6`。合成入力の試験範囲と保存実績を照合した。

| 証拠 | 寸法・設定・帯 | 確認できる範囲 |
| --- | --- | --- |
| Android GPU-A 基準 `51b691ad`、Mesa 基準 `2c13cdb`（Actions 45424947920） | 1600×1200／1597×1199、帯64/256。末尾は48/176行と47/175行。7入力、strength 0/.25/.5/1、warmth・EV は無調整と ±100・±2 の代表設定 | 両環境それぞれ14条件×2帯で全画面 GPU と RGB8 完全一致。[基準記録](gpu-golden-baselines/README.md) |
| 通常 `GpuExportParityAndroidTest` | MIXED 1600×1200、strength 0/.5/1、warmth・EV は 0・0 と +60・+1、帯64/256 | DISPLAY8・tone quantile・Mist factor の一致を検査する。 |
| `MesaExportBandsTest` | 最大1025×4000または257×4096の縦長例、1603×1201の端数例、帯64/256 | 縮小・拡張シェーダーの全画面対帯比較。 |
| 既存 Android 大判 opt-in | 4000×3000／6000×4000、周期的合成 RGB、strength 1、warmth 0、EV 0、帯64/256。RGB16 の別試験は256行 | 試験コードは端数を含む原寸の帯処理と解放を検査する。この設定の大判実行記録は今回確認できていない。 |
| 旧 host 12MP／24MP、保存 #372／#509 | 上記の保全した実測、および24MP単発公開／合成12MP HALF編集後の原寸保存 | 旧12MP帯間一致・台帳値を保全。旧24MPは当時の停止条件で停止。保存実績から全画面対帯一致や内部台帳値は確定できない。 |

### 全画面参照の成立条件

R7 の `tone_apply` 時に入力・profiled・toned の RGBA32F 3枚と smooth の R32F 1枚を同時に保持する。この4枚だけで12MPは624,000,000 B、24MPは1,248,000,000 Bを要する。両条件とも既存の参照用512 MiBを超えるため、GL寸法上限を満たす環境でもこの参照経路は未実施・環境不成立。これは静的な下限であり、実測ピークは未取得。

製品の帯側は `GpuMemoryLedger.EXPORT_BUDGET` の192 MiB（201,326,592 B）。旧24MP案の256 MiBは適用しない。台帳はテクスチャ予約バイト数を扱い、PSSは別の測定項目とする。

### 大判の帯同士を照合する Mesa 任意試験

`MesaGoldenHarnessTest.largeExportBands` は、既存 Android 大判試験の決定論的な周期 RGB 入力で、strength 0.5、warmth +60、EV +1 を検査する。64/256行で出力全行の ARGB SHA-256、縮小 tone 面の SHA-256、p50/p92 を照合する。各帯の処理後にテクスチャ台帳の使用量・残存数がともに0であることを検査し、peak と終了値を出力する。

```bash
EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 ./gradlew :app:testDebugUnitTest \
  -PcinematicGpuMesa=true -PcinematicGpuMesaLargeExport=true \
  --tests '*MesaGoldenHarnessTest.largeExportBands' --no-daemon
```

2026-12-02、Mesa 25.2.8-0ubuntu0.24.04.5、llvmpipe（LLVM 20.1.2、256 bits）、EGL 1.5／GLES 3.2 で任意試験が成功した。最大テクスチャ寸法は16,384。全画面比較は上記の参照台帳下限により未実施。

| 合成入力 | 帯行数 | 末尾行数 | 台帳 peak (B) | 処理終了時 (B／枚) |
| --- | ---: | ---: | ---: | ---: |
| 4000×3000 | 64 | 56 | 39,500,008 | 0／0 |
| 4000×3000 | 256 | 184 | 116,644,676 | 0／0 |
| 6000×4000 | 64 | 32 | 46,959,508 | 0／0 |
| 6000×4000 | 256 | 160 | 147,919,308 | 0／0 |

両寸法で帯間の ARGB・縮小 tone 面の SHA-256 と p50/p92 が一致した。near-white は各帯で12MPが11,982,914、24MPが23,967,552、Mist auto factor は全4件で0.5。追加設定の証拠は上記の1組。旧24MP host の停止記録はその測定時点の結果として保持する。
