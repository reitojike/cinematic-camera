# 正式 APK の事前照合と公開承認の分離

[Issue #476](https://github.com/reitojike/cinematic-camera/issues/476) の採用済み設計（先行実装済み）。対象は今後の正式タグ `vX.Y.Z`。v0.1.0 の本文・成果物は既存の履歴として扱う。開発・アルファ版の公開経路は維持し、版番号検査と排他制御を共有する。[履歴の互換性](https://github.com/reitojike/cinematic-camera/issues/476#issuecomment-6995525723) と [版番号検査の先行分離](https://github.com/reitojike/cinematic-camera/issues/476#issuecomment-6996604444) を前提とする。

## 現行フロー

基点 `b65da1a6` の [internal-release.yml](../.github/workflows/internal-release.yml) を参照。

| 行 | ステップと実際の処理 |
| --- | --- |
| 3–32 | 手動起動、main 限定。`p0-apk-release` グループで実行中のジョブを取り消さない。ジョブ全体が `internal-release` Environment と `contents: write` を使用する。版名はタグ、版番号は同ワークフローの `github.run_number`。Environment の実設定は YAML 外。 |
| 38–62 | 「main commitと未使用tagを確認」。タグ形式、40桁 SHA、main の祖先、未使用タグを確認する。正式版のノートと helper は `GITHUB_SHA` から読み、APK ソースは指定 SHA に detach する。 |
| 63–75 | 「過去の固定署名版より大きいversionCodeを要求」。Draft を含む全ページを取得し、レビュー済みワークフロー SHA の履歴検査 helper を実行する。 |
| 89–122 | 秘密を渡さず lint・単体テスト。「承認後の専用Environment入力を確認して鍵を復元」で一時鍵を作成。「固定署名のrelease APKをbuild」の後、失敗時も一時鍵を削除する。 |
| 123–172 | 「公開pin・package・versionを照合して配布物を準備」。Build Tools 36.0.0 の apksigner で単一署名者と固定 pin、aapt で `dev.cinematic.p0`、版名・版番号、target SDK 37、非 debuggable を確認。SHA-256 と署名レポートを作成し、154行で hidden marker を生成する。正式本文はレビュー済みノートにこの検証ブロックを連結する。 |
| 173–189 | 「tag形式に応じたReleaseへ保存」。`gh release create --target <指定SHA>` が APK・SHA256SUMS.txt・SIGNING.txt を添付し公開する。タグは別途 push していない。開発・アルファの接尾辞に `--prerelease` を付ける。公開前に実際の添付物を承認する段階はない。 |

[本文 helper](../tools/release/compose_stable_release_notes.py) 13–40行でソース束縛行、見出し、UTF-8/LF、予約マーカーを検査し、現行の連結を行う。[履歴 helper](../tools/release/check_internal_version_code.py) 30–59、62–96、102–107行で hidden marker を読み、既存の `RELEASE_METADATA.md` があれば数値 asset ID で取得して GitHub 一覧のサイズ・digest、タグ、APK digest と照合する。両形式があれば番号と固定 pin が一致する必要がある。対象履歴に欠損・重複・不整合があれば止め、候補が最大番号を厳密に超えることを要求する。[PR #479](https://github.com/reitojike/cinematic-camera/pull/479) はこの互換検査を先行して分離し、基点に取り込み済み。Markdown 資産の真正性は GitHub の管理権限に依存する。署名付き資産、候補照合、公開承認は今回の設計範囲。

## 2案比較

| 観点 | Draft Release（推奨） | 非公開 Actions artifact |
| --- | --- | --- |
| 権限・タグ | 現行の署名 Environment を準備で使い、Draft 作成・公開操作に既存水準の `contents: write`。Draft でタグ未生成、公開時に指定 SHA から生成される条件とタグ規則を事前に確認する。Draft の閲覧権限も確認する。 | 署名時は artifact への保存だけ。承認後、既存権限でダウンロードと Release 作成が可能か確認する。公開時のタグ規則は共通で適用し、Draft 固有の制約を回避できる場合に選ぶ。 |
| 保持 | Actions artifact の期限に依存しない。取消・未完成 Draft の保持と処置を管理する。 | リポジトリの保持上限、実際の期限、承認に要する時間を照合。期限切れ・欠損は停止し、新候補への再承認が必要。 |
| 取違い | repository・Release ID・asset ID・実バイトの digest で束縛。同じ Draft が公開される。 | repository・workflow run ID と attempt・artifact ID と外側 digest、展開後の APK とノートの digest で束縛。承認後の再アップロード先でも照合する。 |
| 冪等性 | 同じ ID のみを公開。作成・アップロード・公開の応答不明時は既存状態を照合。 | 元 artifact と公開先の両方を追跡し、未完成の公開先を検出する。公開 API の実行前にアップロード後の実体を再取得する。 |
| 運用負荷 | 本人が一つの Draft 上で本文と添付物を確認でき、承認後の再転送は0回。 | 認証付き取得、期限管理、展開、再転送と照合が増える。 |

GitHub CLI の資産付き作成は複数リクエストで行われる。Draft 中は変更可能で、公開後の不変設定はリポジトリ設定に依存する。Draft のタグ動作は対象設定での確認を採用条件とする。[GitHub CLI](https://cli.github.com/manual/gh_release_create)

## 推奨設計

1. **準備**。レビュー済み main のワークフロー SHA と APK ソースの完全 SHA を別々に固定する。APK ソースが main の祖先で、その SHA に対する必須 Android CI が成功した証拠を固定する。[Android CI](../.github/workflows/android.yml) と [運用](OPERATIONS.md) を参照。正式タグの既存 Draft をビルド前に検索し、復旧対象を先に照合する。新規準備は未使用タグと重複 Release の有無、履歴の最大版番号を確認してから進める。ワークフロー SHA の `release-notes/<tag>.md` から既存の束縛検査を経た公開用 UTF-8/LF 全文を確定する。末尾改行を含めて hash を取り、Release API の本文文字列を UTF-8 に戻したバイト列と完全一致させる。署名 Environment の既存承認で一度だけビルドし、検証・署名済み資料を作成したら一時鍵を削除する。対象 SHA を指定して Draft を作成し、APK、本文、署名付きメタデータ、検証資料を固定する。
2. **照合と承認**。repository、Draft ID、タグ、タイトル、正式版フラグ、ソース SHA、ワークフロー SHA、CI 証拠、署名実行 ID・attempt、許可した全資産の名前・ID・サイズ・SHA-256 を候補記録に束縛する。Draft の認証付き API で取得した実 APK をハッシュし、apksigner の単一固定署名者と aapt の applicationId、非 debuggable、target SDK、versionName＝タグ、versionCode＝採番を確認する。全履歴との単調増加、署名付き資料、Draft の target と承認対象ノート全文を照合する。ソースの一致は制御した checkout・ビルド記録と署名済み束縛で確認する。本人が Draft ID・タグ・ソース SHA・APK SHA-256・versionCode・ノート全文とその SHA-256 を確認し、候補記録全体の digest を指定して「この候補の公開を承認」と記録する。提案する記録先は GitHub の対象 Issue 上の本人アカウントによるコメント。公開ジョブは数値コメント ID から本人の確定済みアカウント ID、候補 digest、承認文、編集・撤回の有無を確認する。曖昧な承認、候補差替え、編集後の承認は新しい明示承認を要求する。
3. **公開直前**。署名秘密を持たない公開ジョブが同じ排他グループ内で最新の承認・CI・main 祖先・タグ状態・Draft 本文全体・資産一覧および取得したバイトを再照合する。履歴は全ページと全 Draft を読み直し、承認済み候補自身だけを ID と完全一致の確認後に最大値計算から除く。候補の版番号を超えるか等しい他候補があれば停止する。公開は数値 Release ID を指定して Draft フラグを解除する操作に限定する。既存タグを偶然同じ SHA に向いていることだけで受け入れない。公開操作の時点まで他のワークフロー・人手によるタグ作成や Draft 編集を排除できることを採用条件とする。GitHub の読取と更新は別操作で、Actions の排他は手動 UI や別の書き込み経路に及ばない。既存権限・運用で書き込み経路を制御できない場合は公開しない。
4. **公開後**。公開側の取得経路で同一 Release ID、正式版フラグ、本文、全資産と実 APK を再取得して照合する。タグ ref を解決してコミット SHA を確認する。公開済みで差分があれば事故として記録し、後続公開を停止する。自動削除・上書き・再公開を避け、処置は本人判断とする。

待機中は Actions のジョブを占有しない。準備、既存配布、公開を同じグループで直列化し、保留中に別の配布が進んだ場合は最新履歴で再判定する。異なる workflow の run_number は別系列のため、採番は既存固定署名経路の系列を継続する。並行グループを FIFO とみなさず、待機実行が置換された場合は読取照合から再開する。作成前から repository・タグ・候補の固定入力・署名実行を記録し、書き込みの応答不明時はタグ・全 Release と資産を再取得する。同じ実行でアップロード応答を失った場合は、元の全配布資産を用いて Draft 上にある全資産を再照合し、対象のアップロード結果を確認する。別実行で正式版を再準備する場合は、元の5配布資産（APK、CMS メタデータと署名、SHA256SUMS、署名レポート）が揃った Draft を対象とする。元の署名済みバイト、main 祖先、必須 CI、署名時のワークフロー SHA にある承認済み本文、全履歴を確認する。完成済みなら同じ Release ID と候補 digest を再掲し、候補記録だけが存在しない場合は元の配布資産に束縛した候補記録のみを添付する。配布資産の欠落、アップロード未完了、タグ競合、複数候補、取得不能または不一致で停止する。署名済み資産の保管面を増やさないため、追加の保管先を設けず、再ビルドや Draft の削除を復旧手順に含めない。公開応答不明で完全一致の公開済み状態を確認した場合は成功として収束する。

## versionCode メタデータの分離

正式版・開発版・アルファ版ともに、同じ Release に `RELEASE_METADATA.json` と分離署名 `RELEASE_METADATA.p7s` を付ける。提案形式は UTF-8/LF の JSON と DER の CMS 署名（SHA-256）。JSON の実バイトを署名し、検証前に再整形しない。スキーマ版、repository、タグ、ソース SHA、ワークフロー SHA、署名実行 ID・attempt、applicationId、versionName、整数 versionCode、固定証明書 SHA-256、APK ファイル名・サイズ・SHA-256、公開本文 SHA-256 を必須とする。重複キー、未知のスキーマ、型・範囲違反を拒否する。新形式では本文に内部マーカーを追加しない。

既存鍵での CMS 署名が鍵の用途と現行 Environment の制約に適合することを実装着手時に確認する。利用可能なら APK ビルドと同じ承認済みジョブで APK 検証後、一時鍵の削除前に署名する。鍵の保持範囲が変わるため本人判断を要する。取得側は CMS の単一署名者と実バイトへの署名を検証し、署名者証明書の DER SHA-256 を既存 pin と照合する。APK 自体の署名証明書も独立に同じ pin へ照合する。CMS 内の証明書を無条件に信頼しない。秘密やその値は資料に置かない。[公開物の確認](PUBLICATION_REVIEW.md) を適用する。

公開版と Draft の固定署名履歴すべてで新形式を優先し、署名・APK digest・タグ・本文 digest を検証する。旧形式は新形式の両資産が存在しない既知の移行前 Release に限り、#479 の Markdown 資産検証、次いで本文 marker を使用する。固定 allowlist は対象リポジトリの公開 Release 一覧から確認した移行前の固定署名版30件の数値 ID とし、準備・公開の両方で [履歴 helper](../tools/release/check_internal_version_code.py) の `LEGACY_RELEASE_IDS` を適用する。確認した旧形式は `v0.1.0` が Markdown 資産、その他29件が本文 marker。移行後の dev/alpha も CMS 署名付きで配布し、新しい ID を旧形式の対象へ追加しない。複数形式がある場合は共通項目を照合し、読めない資産、片方だけの署名ペア、両方欠損、重複、不整合で停止する。対象の識別には APK 名と既存 marker・資産名に加え候補記録と移行時の対象 ID を使い、識別証拠が消えた既知の対象も検査に含める。#479 の全ページ列挙、範囲、重複、最大値の検査と旧形式の処理は再利用する。署名資産の検証と公開直前の照合は追加範囲。

## 将来の検証ケース

合成 fixture と記録型の API 代替を使用し、実際の公開 API を呼ばない。正常系は公開更新の要求が承認済み ID へ1回だけ記録され、再取得も全項目一致することを確認する。拒否系は公開更新要求0件、公開状態とタグ ref が変化しないことを確認する。

| ケース | 注入する状態と観測点 |
| --- | --- |
| 正常・未承認 | 一致かつ本人承認でのみ進む。承認なし、別人、別 digest、撤回・編集は公開前に停止。 |
| ノート改変 | 末尾改行だけの変更を含め digest と全文差分で停止。 |
| APK 差替え | 同名別 ID、同 ID の異バイト、固定署名でも異なる APK を拒否。署名・package・debuggable・版名・版番号の違反も個別に拒否。 |
| 既存タグ・ソース違い | 事前に存在するタグ、承認待ち中に作られたタグ、Draft target 不一致、必須 CI 未成功を拒否。 |
| versionCode 逆転 | 旧本文・Markdown・署名付き資産と Draft を複数ページに混在させ、最大値以下・重複・欠損・改変を拒否。候補自身を誤って比較対象に含めない。 |
| 並行実行 | 同一タグの競合は候補1件まで。別タグの先行公開で版が逆転したら後続を拒否。排他外からの更新を制御できない状態では公開を許可しない。 |
| 再実行・応答不明 | Draft 作成、添付、公開それぞれの応答を失わせる。既存状態が一致すれば同じ ID を再利用し、二重作成・再ビルド・二重公開が0件。全配布資産がある部分状態では候補記録だけを補完する。配布資産欠落、不一致、取得不能では停止。 |
| 公開後不一致 | 公開側の本文・タグ・取得 APK を改変した応答で事故を記録し、後続公開と自動書き換えを止める。 |

## 目的への効き方

正常な経路では候補の署名ビルド1回、承認後の再ビルド0回、同じ Draft への公開操作1回となる。本人が実 APK と全文を確認した組み合わせに承認を束縛し、承認待ち中の編集・差替えを公開前の再取得で検出する。回数は設計上の期待値。

## 実装状態（2026-12-02 時点）

- **採用・先行実装済み**: 固定署名鍵による `RELEASE_METADATA.json` への CMS 分離署名（`RELEASE_METADATA.p7s`、DER、SHA-256）、`.github/workflows/internal-release.yml` の 3 段階化（準備・公開・公開後照合）、`tools/release/` 配下の照合 helper と合成 fixture 8 ケースの単体試験を先行実装済み。
- **Environment の実態**: `internal-release` Environment は `main` 限定 branch policy のみ（required reviewers なし）。署名秘密を持たない公開ジョブは `internal-release` Environment を指定しない。
- **排他の現在状態**: 現時点で `v*` タグ ruleset は未追加（別途承認手続き中）であり、公開直前・公開後の再照合による検出ベースで先行運用する。実リリース公開・試験公開・タグ作成は引き続き個別承認の対象。
