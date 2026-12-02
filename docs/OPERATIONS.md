# リポジトリ運用とAPK配布

現行計画は [ロードマップ v4](cinematic-camera-roadmap-v4.md)。以下は共通メッセージ改修の個別規則です。レーン5の規則・部品のみのPR-Aは追加の見た目承認不要だが、
最終headのrequired CI・canonical/独立レビュー・必須Android手動回帰の証拠をそれぞれ記録する。
PR-B〜Eは主要状態のscreenshotと文言差一覧に対する本人承認前にマージしない。未実施検証は合格扱いしない。
原文指示は [共通メッセージ改修指示書](DEVELOP_UI_REFACTOR_INSTRUCTIONS.md) を参照する。

ロードマップv2（2026-11-12）の範囲内で本人が包括許可した一般試験・文書・CI・挙動不変整理等は、以下の「マージ許可」に含む。個別承認が必要な変更と安全停止条件は除外し、最終CI・canonical・独立レビュー・未解決0の条件は常に維持する。承認の範囲は末尾の「作業と承認の境界」を参照する。

2026-11-01に`reitojike/think-canvas`の現在のmain、実際のruleset、CIと配布手順を読み取りで確認した。
独立した`reitojike/cinematic-camera`をprivateで初期化し、公開前検査後に利用者の明示承認でpublicへ変更した。
think-canvasのソース・設定・署名秘密は変更・コピーしない。

## 初期化と以後の変更

初回のみ、検証済みP0ソース・最小CI・この運用手順をmainの最初のcommitとして配置する。これは空の新規リポジトリの初期化であり、既存mainへのPR mergeではない。初期commit後にmain保護を適用・確認する。

以後は`feat/...`、`fix/...`、`chore/...`などの作業branchからmainへ**Draft PR**を作る。build / unit / lint、現在のheadに対するレビューと未解決会話、mainとの差分を確認し、利用者のmerge許可がなければmerge前で停止する。APPROVEの代行、admin merge、チェック免除、force pushによる回避は行わない。

## 最終headの独立レビューとマージ条件

think-canvasの[現行収束手順](https://github.com/reitojike/think-canvas/blob/main/docs/runbooks/post-pr-convergence.md)に従う。
本P0には独自のGMD/IME quarantineを移植せず、実際のAndroid CIとserver設定にある必須チェックを使う。

開発は原則Issueを起点とし、既存の適切なIssueを再利用する。現在/直近の限定作業だけを起票し、
目的/背景/範囲/対象外/AC/検証・停止条件を定めてからbranch/PRを関連付ける。
途中からIssueを整備した場合も事実に沿って記録し、先にIssueが存在したように扱わない。

1. baseはmain、最新base/headとmergeabilityを確認する。behind・不明なら更新後のheadで再検証する。
2. 最終candidate headを固定し、実際に必須のCIが全て成功していることを確認する。
3. GitHubのPRへtop-levelの `@codex review` を依頼する。最後の依頼より後で、現行headに対応すると
   確認できるfindingなし、または指摘解消済みの結果をcanonical evidenceとする。時刻/対象が不明ならHOLD。
4. 作者自身のself-reviewを独立承認に数えない。実装担当と独立したreviewerの明示的OKを記録し、
   P1/P2等のmaterial findingを解消する。独立agentの結果とGitHubのformal APPROVEは別物であり、
   formal APPROVEを代行しない。別providerの利用は保存・privacy・署名・レビュー手順等のリスクに応じ検討する。
5. outdatedを含む全threadを確認して未解決0件にする。適用外も理由を記録し、必要な会話を勝手に消さない。
6. 上記と作業範囲内のmerge許可が揃う場合だけ通常mergeする。レビュー後のhead変更ではCI/レビューを再取得する。

canonical結果・独立OK・CI・base/threadの証拠がmissing/pending/unknown/stale/failedならmergeはHOLD。
待機中も独立して安全な別作業は続けられるが、代替経路やadmin bypassでmergeしない。
GitHub Copilot/CodeRabbitの指摘は参考であり、canonical Codex reviewの代用にはしない。

bounded correctionは原則2 roundまで。同じfamilyの指摘が繰り返される場合、または3 round目が必要な場合は、
read-onlyで関連surfaceとauthority/責務/rollback境界を確認し、限定補正・別責務のfollow-up・設計再検討を選ぶ。
回数を避けるためのfinding細分化、blind rerunや閾値緩和はしない。収束した最終headでcanonical reviewを依頼する。

## RenovateとCodeRabbit

Renovateは既存のonboarding PRを確認して有効化し、重複config/Issueを作らない。
依存PRにも最終headの独立レビュー・canonical review・必須CI等を適用する。無条件automergeは有効にしない。
CameraX 1.6.2等の合意した固定版を更新候補の存在だけで変更せず、対象依存の仕様条件を先に確認する。

CodeRabbit自動レビューは本repoの `.coderabbit.yml` の `reviews.auto_review.enabled: false` で停止する。
他repo/account-wide設定、GitHub App権限やOAuthは変更しない。設定反映と実際のbot結果を区別して確認する。

## main 保護

[Protect main ruleset](https://github.com/reitojike/cinematic-camera/rules/26313219) の適用状態を GitHub で確認する。
main の削除・non-fast-forward 更新を禁止し、PR 経由、レビュー会話の解決、strict の必須チェックを維持する。
必須チェック名は GitHub Actions の `lint・unit・build` と `ATD experiment (not GPU evidence)`。
マージ前は実際の適用ルールと最終 head のチェック結果を照合する。既存保護の弱体化や bypass actor の追加は行わない。

## Android CI

[Android checks](../.github/workflows/android.yml) は製品の lint・単体試験・ビルド、rawprobe の単体試験・ビルド、両APKのJNI分離、Mesa のシェーダー・画素回帰を別々に実行し、必須の全体チェックで結果を集約する。各runの結果とartifactを確認する。

- 製品の一時debug署名APKとテストレポートはCI runのartifactであり、固定署名の配布APKに使わない。
- Mesa・単体試験・CIの成功は、Pixel 9a での実機確認を代替しない。

### ローカル確認と証拠

差分に応じて `./gradlew :app:lintDebug :app:testDebugUnitTest :app:assembleDebug --no-daemon`
（Windows は `gradlew.bat`）、`git diff --check` と [公開前検査](PUBLICATION_REVIEW.md) を実施する。
文書のみの変更にも GitHub 側で実際に適用される必須チェックを求める。
実行したコマンド・対象 head・成功/失敗/skip と、未実行・環境不成立を Issue / PR に記録する。
ビルド、合成試験、実機の検証結果は実行環境と確認した範囲を明示する。

### 非 GPU の ATD 実験

[ATD experiment](../.github/workflows/atd-experiment.yml) の起動条件・許可リスト・期待試験数と回収物に従う。
適用される必須チェックは GitHub の main 保護で確認する。指定メソッドの実行と成果物を workflow で検査する。試験の失敗・未実行・skip は不合格とする。
公開は安全な要約と検証済み合成画像に限り、生ログ、JUnit XML/HTML、端末識別情報、未許可画像を添付しない。
GPU・実機の検証はそれぞれ対応環境で行う。

## 専用固定署名の配布

現行の `internal-release.yml` は専用固定署名の配布に使用している。Environment `internal-release` / main 限定、applicationId `dev.cinematic.p0`、非 debuggable を維持し、他 project の鍵を流用しない。旧 P0 の一時 debug 署名配布は別経路である。

2026-11-12 の [v0.1.0-dev.1](https://github.com/reitojike/cinematic-camera/releases/tag/v0.1.0-dev.1) は versionCode 15、署名 1、既存公開証明書 SHA-256 `2E84FE61E2D9E71CD35F8D3235BE7F606E622B89F29EDCD9925E4BDA6BCE193C` と一致。公開 APK の hash / SHA256SUMS / GitHub asset digest を照合した。配布物は `cinematic-camera-internal.apk` / `SHA256SUMS.txt` / `SIGNING.txt`。この照合は端末更新、写真・設定保持、バックアップ復旧の確認を代替しない。

### 導入時の提案記録（Issue #27）

以下の未作成・未承認・未実施という記述は導入当時の状態を残したもの。現在の配布状態は上記と実 Release を参照する。新規鍵、署名設定変更、復旧操作への継続許可を意味しない。

| 対象 | 提案する具体値/条件 |
|---|---|
| repo / Environment | `reitojike/cinematic-camera` / `internal-release` |
| deployment branch policy | selected branch `main` のみ。PR branchで署名秘密を使わない |
| 専用key | 新しいPKCS12、RSA 3072 bit、有効期間10000日、仮alias `cinematic-internal`、証明書CN `Cinematic Camera Internal`。生成は承認後 |
| Environment Secrets | `CINEMATIC_INTERNAL_KEYSTORE_BASE64` / `CINEMATIC_INTERNAL_STORE_PASSWORD` / `CINEMATIC_INTERNAL_KEY_ALIAS` / `CINEMATIC_INTERNAL_KEY_PASSWORD` |
| Environment公開変数 | `CINEMATIC_INTERNAL_CERT_SHA256`。承認後に作った証明書の64桁hex。現時点では値を捏造/登録しない |
| build | `CINEMATIC_SIGNING_MODE=stable_internal` を明示した `assembleRelease --no-configuration-cache`。packageは `dev.cinematic.p0`、debuggable false |
| 配布物 | `cinematic-camera-internal.apk` / SHA256SUMS.txt / 公開証明書SIGNING.txt。既存tag上書き不可 |

default debug buildでは署名入力を要求しない。stable modeは入力不足/未知mode/configuration cache要求/ファイル欠落で停止し、
debugへ黙ってfallbackしない。署名前のlint/unitには秘密を渡さず、鍵をrunner tempへ復元してbuild後always削除する。
単一署名とpin/package/version/targetSdkを確認してからReleaseへ保存し、秘密をartifact/ログへ含めない。
固定署名jobではGradle Actionsのcacheを無効化し、署名buildはbuild cache / configuration cache / Build Scanを使わない。
checkoutの認証情報は永続化せず、Release API用tokenは必要なstepだけへ渡す。通常のDebug CIと既存debug配布は変更しない。

新しい固定証明書のfingerprintは未作成で、GitHub上のEnvironment/Secrets/変数作成・固定署名workflow実行・安定更新の実機確認も未実施。
local-onlyで既存当projectのdebug keyをfixtureとして使う場合も、それは新しい固定署名keyでも配布APKでもない。
鍵の値をAPIで読み戻したり、他projectの鍵を流用したりしない。

承認後はEnvironmentのmain限定policyを先に適用し、専用keyを安全にバックアップして4Secretsと公開pinを登録する。
値をログ/コマンド引数へ出さず、正規CLIのstdin等で登録する。新しいtag/承認済みmain SHAで手動dispatchし、
署名/ハッシュ/上書き更新を確認する。internal workflowのversionCodeはそのworkflow内のrun_numberを使う。
全ページの既存Release（draftを含む）の固定署名履歴を、[採番検査](../tools/release/check_internal_version_code.py) に従い照合する。Release本文の有効な番号・証明書markerと `RELEASE_METADATA.md` の両形式を受け付け、両方ある場合は一致を要求する。メタデータ資産を使う場合はタグ・版番号とAPKのdigestも照合する。
有効な根拠がない場合、照合不一致、重複番号またはAPI取得失敗では停止する。候補が履歴の最大番号を超えなければ署名前に停止する。過去のRelease・APK・番号記録を削除・改変して回避しない。

最初の固定署名版は現在の一時debug版と署名が異なるため、上書き更新できない。必要な写真/ログ/設定の退避と
初回の手動移行は本人が判断する。以後も同じ鍵と増加versionCodeを維持する。端末の削除/インストールは自動実行しない。
本Draftは夜間の通常機能merge許可だけでは取り込まず、上記の別途明示承認を待つ。

### 初回移行でデータを失わないための停止条件

同じapplicationIdの異なる署名への置換は通常の更新ではない。現行manifestは`allowBackup=false`で、
cloud backup / device transferも除外しており、Androidの自動復元を移行手段として約束しない。
旧APK・既存Release・旧アプリは準備中に削除しない。次を本人が確認できるまで初回移行を止める。

1. `Pictures/Cinematic Camera/`のJPEG/DNGと`Movies/Cinematic Camera/`の動画をアプリ外の独立した保存先へコピーし、
   件数・サイズ・hashと実際に開けることを確認する。MediaStoreへの保存とバックアップ完了は別である。
2. アプリ専用領域の旧撮影物・`files/reports/`のログが必要なら、それぞれの取り出し可否を先に確認する。
   検証レポートの共有は現在のログ末尾（最大128KiB）であり、全セッションの完全な書き出しではない。
   取り出せない必要データがある場合は、旧アプリを保持して移行方法を別途検討する。
3. `capture-probe`の端末内設定には完全なexport/import機能がない。必要な設定値を控え、手動再設定できるか確認する。
   設定の完全保持が必須なら、現提案だけでは初回移行できない。別途移行設計が必要である。
4. 退避が検証でき、データ消失の範囲と初回導入方法を本人が別途判断した後にだけ端末移行へ進む。
   以後の固定署名更新でも写真・設定を保持できたか本人が実機確認する。ここでは削除/再インストールを許可されたと扱わない。

### 鍵のバックアップ・復旧と配布停止

鍵の生成前に、本人が保管先・管理者・復旧方法を決める。提案は、repo/ソースZIP/Actions artifact/cacheから分離した
暗号化バックアップを独立した2か所へ置き、パスワードを鍵と別に管理すること。PKCS12とalias、公開証明書SHA-256、
有効期限、最後に配布したversionCodeを復旧台帳へ残す。鍵やパスワードそのものをIssue/PR/会話/コマンド引数へ書かない。
GitHub Secretsは配布用の写しであり、値を読み戻せないためバックアップの代わりにしない。

登録前の復旧確認ではバックアップのコピーを保護された一時領域へ戻し、同じaliasで開けること、証明書pinが一致すること、
ローカルの非配布fixtureを署名・検証できることを確かめる。新規の鍵/保管/復旧試験は承認後にだけ行う。
一時コピーは試験後に削除するが、原本・バックアップ・既存配布APKは削除しない。

Secretsの欠落/誤設定なら配布を止め、承認後に同じ鍵のバックアップから復旧する。pin不一致をpinの書換えで回避しない。
鍵紛失・破損で有効なバックアップがなければ既存アプリへの継続更新はできない。新規鍵を同じ鍵として扱わず、
別のアプリIDまたは初回移行を含む設計を本人と再検討する。漏えいが疑われた場合も署名・配布を止め、影響と対応を別途判断する。
Play App Signingの鍵再設定や署名rotationはこの経路には導入していない。

不具合版から戻す場合は、レビューした既知の正常ソースを同じ鍵・より大きなversionCodeで改めて配布する。
旧APKへのdowngradeやデータ消去で戻さず、データ形式の後方互換性を確認できない場合は配布を止める。
端末の初回導入・同一署名の2版間更新・写真/設定保持・復旧は各確認記録で判断する。CIや公開APK照合だけで確認済みとしない。

根拠: [Androidのアプリ署名](https://developer.android.com/studio/publish/app-signing)、
[versionCode](https://developer.android.com/studio/publish/versioning)、
[GitHub run_number / run_attempt](https://docs.github.com/en/actions/reference/workflows-and-actions/contexts)、
[Gradle Actions cache設定](https://github.com/gradle/actions/blob/main/docs/setup-gradle.md)。

## 正式版の公開本文を先にレビューする

正式タグ `vX.Y.Z` の[公開本文](../release-notes/v0.1.1.md) は `release-notes/<tag>.md` に置きます。先頭行は `<!-- cinematic-notes-source: <APKの40桁main SHA> -->`、その直後は版名入り見出しと公開する本文です。この行は公開本文には含めません。本文は UTF-8/LF とし、検証情報用の予約マーカーを含めません。

対象版の本文をレビューしてから、そのファイルを含む main の workflow 側 SHA を実行対象にします。APK をビルドする main の SHA は引数 `commit` で別に固定します。ノートや検証ツールを載せたコミットに、APK ソースを置き換える必要はありません。正式版は本文ファイルの欠落・不正・APKソース不一致なら署名前に停止し、公開直前にも同じ workflow SHA の入力を再検証します。開発版・アルファ版は既存の定型文・`--prerelease` 経路のままです。

### 正式版の事前照合・承認・公開フロー（#476）

正式タグ `vX.Y.Z` の公開は [internal-release.yml](../.github/workflows/internal-release.yml) 内で 3 段階（準備・公開・公開後照合）に分離しています。詳細は採用済み設計 [RELEASE_PRECHECK_DESIGN.md](RELEASE_PRECHECK_DESIGN.md) を参照してください。

1. **準備（`stage=prepare`）**: `internal-release` Environment（`main` 限定の branch policy、required reviewers なし）で固定署名 APK をビルドし、検証済み公開本文（hidden marker なし）、`RELEASE_METADATA.json`、固定署名鍵による分離 CMS 署名 `RELEASE_METADATA.p7s`（DER、SHA-256）、`SHA256SUMS.txt`、`SIGNING.txt` を生成する。一時鍵を削除したうえで対象 SHA を指定した Draft Release を作成し、Draft ID・CI 証拠・許可資産 ID/サイズ/SHA-256 を束縛した `RELEASE_CANDIDATE.json` を添付する（Draft 作成時点ではタグ未生成）。
2. **本人承認（Issue コメント）**: 本人が Draft の実 APK・公開本文全文・`candidate_digest` を確認し、対象 Issue（既定 `#476`）に編集なしのコメントで `この候補の公開を承認` と `candidate_digest` を記録する。曖昧な表現、編集後のコメント、後続コメントでの撤回は拒否する。
3. **公開（`stage=publish`）と公開後照合**: 署名秘密を持たない公開ジョブ（`internal-release` Environment 指定なし）が、承認コメント・必須 Android CI・main 祖先・未使用タグ・Draft 本文全文・全資産の実バイト・CMS 署名・実 APK（`apksigner`/`aapt`）・全ページ/全 Draft の `versionCode` 履歴を再照合し、すべて一致した場合に限り数値 Release ID の Draft フラグ解除のみを実行する。直後の公開後照合ステップで公開側 Release（ID/タグ両経路）・本文・資産・実 APK・タグ ref のコミット SHA を再確認し、不一致があれば自動削除・上書き・再公開を行わず事故として記録して停止する。

現時点で `v*` タグ ruleset は未追加（別途承認手続き中）であり、公開前後の排他は検出ベースで先行運用しています。workflow の整備と本文のレビューは、対象版の公開承認を代替しません。

## v0.1.0 正式版の配布方法（公開は個別承認）

`internal-release.yml` の同じ固定署名経路で正式版と開発版を配布する。正式タグへの対応だけで v0.1.0 の公開条件が満たされたとは扱わない。

- 既存 [internal-release workflow](../.github/workflows/internal-release.yml) は `vX.Y.Z` を正式 Release、`vX.Y.Z-alpha.N` / `vX.Y.Z-dev.N`（N は1以上）を pre-release として扱う。署名・main 限定・秘密の扱い・公開前検証は共通で維持する。dev 版の表示だけを変更せず、APK versionName が正式タグと一致する新規 build を行う。
- 同じ固定署名・applicationId・workflow run_number 採番を維持する。全ページ・draft を含む既存配布の最大番号より大きい versionCode だけを許可する。dev.1 の 15 を根拠に次を 16 と予約しない。
- v0.1.0 はロードマップv2のCPU/診断経路削除・試験移動・GPU前提整理を対象とする。D0で設計し、GPU回帰を前提に数日の本人使用結果と致命的不具合なしを確認してCPU削除、その後D1〜Dnの小PR、続いてMesa全工程の基準画像比較CI移行へ進む。詳細は #290 / [GPU_ENGINE](GPU_ENGINE.md)。基準の採用・更新は本人判断。
- 24MP/SIGMA fpを最優先とし、別ファイルならv0.1.0と並行、競合箇所は24MPを先にする。v0.1.0は24MP完成を待たず、完成済みなら含める。24MP完成時のdev.N配布も都度承認を得る。
- 配布中dev.1の保存取消後の設定変更（#357）は今すぐ並行する。GPUの24MP保存と保存状態コードが競合する場合のみ24MPを優先し、#357の競合部分を後に回す。確認済み取消だけ新世代保存を許し、公開状態不明・cleanup未確認のHOLDを維持する。保存挙動の変更内容をマージ前に本人へ提示し、確認を受ける。
- 様子見結果、未解決 Issue の扱い、最終 head の CI/review/未解決 thread、必要回帰を確認し、対象 main SHA と残課題を提示して正式配布の承認を得る。計画や dev 配布の承認を正式配布へ広げない。
- 承認後、未使用タグと指定 SHA で実行する。公開 APK の署名・package・version・非 debuggable・hash、tag commit を再照合する。既存タグ・配布物は上書きしない。
- 問題時は既知の正常 source を同じ署名・より大きな versionCode で再配布する。旧 APK への downgrade やアプリ削除で戻さない。

正式配布前の最低限の本人実機確認はプレビューと保存を各1回とし、実機操作・配布は個別承認する。applicationIdを変えると既存アプリの更新ではなく別アプリとなり、同一IDでも署名が異なると通常の上書き更新はできない。IDや署名の変更だけで既存データが自動消失するわけではないが、アンインストールすると内部データは消失するため回避手段として行わない。

workflow の正式タグ対応は配布許可ではない。鍵・署名設定の変更、tag 作成、Release 公開、端末の操作は別途承認後に行う。

### 作業と承認の境界（ロードマップ v2）

計画内の一般試験・文書・CI、挙動不変の整理、依存を確認した診断/旧資料の整理、前提達成後のCPU削除、承認範囲で意図した挙動に戻す不具合修正は自律的に進め、結果を報告する。通常のCI・canonical/独立レビュー等のマージ条件は省略しない。
新機能・UI・見た目、GPU基準画像採用/更新、配布、実機操作、原本/保存データ影響、権限・通信・容量へ大きく影響する依存追加は都度承認する。「迷う場合は進めて報告」はこの個別承認と安全停止条件を除く範囲に限る。
原本変化、別写真混入、不正な資源解放、意図しない再試行、GPU帯/full不一致は停止して確認する。CPU参考差や旧速度目標未達と混同しない。

## Pixel 9aで受け取る

1. GitHub Releases で承認済みの正確なタグを開き、対象ソースを確認する。Assets の `cinematic-camera-internal.apk`、`SHA256SUMS.txt`、`SIGNING.txt` を使用する。通常のCI artifactや旧debug署名APKと混同しない。
2. インストール前に、APK の SHA-256、署名、applicationId、版名と versionCode を対象版に照合する。既存版を更新する場合は同じ署名・applicationIdと、より大きい versionCode を確認する。署名不一致なら停止し、上書きできないことを報告する。既存アプリや写真・設定は削除しない。
3. 実機操作は対象版の個別承認後に行う。確認項目は対象版ごとに決め、正式配布前の最低限の本人確認は上記のプレビュー・保存を各1回とする。実施した結果と未確認条件を分け、関連Issue／PRと対象版のリリースノートから辿れるようにする。

## 読み取った参照元

- [think-canvasの変更・レビュー運用](https://github.com/reitojike/think-canvas/blob/main/docs/runbooks/change-review.md)
- [main ruleset](https://github.com/reitojike/think-canvas/rules/24034192)
- [Android CI](https://github.com/reitojike/think-canvas/blob/main/.github/workflows/android.yml)
- [Internal APK release](https://github.com/reitojike/think-canvas/blob/main/.github/workflows/internal-release.yml)
- [Android実機配布](https://github.com/reitojike/think-canvas/blob/main/docs/runbooks/device-verification.md)
- [実際のpre-release v0.1.0-alpha.13](https://github.com/reitojike/think-canvas/releases/tag/v0.1.0-alpha.13)

参照時点のファイルSHA: Android CI `9094815f7dc7b6ab5ccfebd05512b65c6962e5b3`、Internal release `8266b53b714b0e5b8e743412b6b2096e2e430063`、device-verification `7dbe3cb71bd79f8d3855e00101c815d5d0bb9fe5`。

## 予約済み AVD での保存回帰

[共有端末運用](MANAGED_DEVICES.md)に従い、同一 head の通常 APK と試験 APK を使う。既存の設定・写真を保持し、
自作合成素材だけを用いる。実行 head、selector、結果と停止理由を記録し、失敗・解放不明時は証拠を保持する。

### 取り込みから FGS 保存まで

`ForegroundExportOwnerTest` を `isolated=true` で実行する。
結果注入は `importedSyntheticDngEditsAndPublishesThroughRealForegroundService` と `importUiFgs=true`、
標準 picker は `documentsUiSyntheticDngEditsAndPublishesThroughRealForegroundService` と `importUiFgsDocuments=true` を指定する。
既に許可済みの fixture アプリを使用する。実 picker は Downloads の自作64×48 DNG を完全一致で選択し、
曖昧・不在なら停止する。原本とコピーの hash、編集・FGS と公開 JPEG の一致、owner 解放を確認する。

### Host restart

`python -B tools/save_recovery/run_restart_cases.py --suite <boundaries|ui|acceptance>` で adb を呼ばない計画を確認する。
予約済み API 29+ エミュレーターに同一 head の APK を導入し、同じコマンドに `--execute --serial <serial> --output <private-dir>`
を加えて逐次実行する。再試行では新しい合成素材と case ID を使う。
旧 PID の終了と異なる新 PID、各ケースの `OK (1 test)`、原本・journal・receipt の照合を確認する。
失敗時は停止し、原因を調べずに再実行したり、skip や期待値の緩和で通したりしない。URI・PID を含むログは非公開で保持する。
公開 receipt 後・seed 前の新要求拒否は `SaveRecoveryFactoryAndroidTest#durablePublicReceiptBeforeSeedRejectsSeparateRequest` を
`isolated=true saveRecovery=true` で別に確認する。合成 seed の host force-stop、process 内 factory 境界、
実 writer 終了、実機 LMK は証拠を区別する。

### 保存ベンチマーク

同じ AVD・image・host driver と合成入力で比較する。通常工程記録の意味と欠測範囲は [SAVE_TIMING](SAVE_TIMING.md) に従う。
専用worktree/buildを使い、同領域のGradleはgolden wrapperも含めて直列に実行する。

`SaveTimingAndroidTest#captureSaveStageBenchmark` は `isolated=true`、`saveBenchmark=true`、
英小文字・数字・ハイフンからなる未使用の `saveBenchmarkRun` を必要とする。
固定 `writeSyntheticTrialDng`（1600×1200、orientation=1）、strength=.45、製品の帯256で
通常保存を4回行う。save-0はwarm-up、save-1〜3が測定。各回の新規attemptだけを
外部app領域 `save-benchmark/<run>/save-N.tsv` へ抽出する。
試験用写真は成功後にその試験が作った正確なURIだけ削除する。失敗時は証拠を残し停止する。

```text
adb -s <reserved-emulator> shell am instrument -w -r -e isolated true -e saveBenchmark true -e saveBenchmarkRun <unused-run> -e class dev.cinematic.p0.metrics.SaveTimingAndroidTest#captureSaveStageBenchmark dev.cinematic.p0.test/androidx.test.runner.AndroidJUnitRunner
adb -s <reserved-emulator> pull /sdcard/Android/data/dev.cinematic.p0/files/save-benchmark/<unused-run> <local-output>
```

source commit・APK hash/種別/versionCode・入力条件・帯高・AVD/driver版と各snapshotを外側の
実験メタデータで対応付ける。同じversionCodeでもbefore/afterを混同しない。
各attemptでSAVE/PUBLISHEDと工程COMPLETEDを確認し、NAや省略・失敗は0へ補間せず除外数を示す。
累積snapshotを単純結合せず、RESOURCE_CLOSEの正当な反復イベントも重複削除しない。
各工程の生値・有効n・中央値を保持する。GPU_RENDERとB1〜FINALは合算しない。
計測範囲外の処理があるため、工程の和を保存ボタンから完了までの時間と呼ばない。
