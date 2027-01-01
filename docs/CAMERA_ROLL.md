# カメラロールの設計と合成検証

現在の利用者向け契約は [Living Spec](../specs/library/spec.md)。ここでは、同じ契約を保つための実装境界と再実行する合成確認を扱う。過去の作業状態・試験結果は [Issue #251](https://github.com/reitojike/cinematic-camera/issues/251) と各PRへ記録する。

## 問い合わせとページング

[PhotoRollRepository](../app/src/main/java/dev/cinematic/p0/photoroll/PhotoRollRepository.kt) は MediaStore の画像・動画collectionを `VOLUME_EXTERNAL` で読み、OSが許可した項目だけを対象にする。
[CameraRollMedia](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollMedia.kt) が種類判定・SQL条件・共通順序を定義する。

- pending / trash除外、種類、volume / relative folder、共通keyset境界をSQLへ入れてから、各collectionを `pageSize + 1` 件に制限する。値はバインドし、フォルダ名をSQL文字列へ連結しない。
- 結果を完全URIで重複排除し、日付NULLを最後、追加日時降順、ID降順、volume昇順、同値なら画像→動画で統合する。共通cursorで次ページへ進み、collection別offsetは進めない。
- 既定ページサイズ60、許容範囲1〜200。追加読込では既存一覧と完全URIで統合し、初回のフォルダ一覧を引き継ぐ。動的なMediaStoreの固定snapshotではない。
- フォルダは全アクセス範囲から別のmetadata queryで列挙する。現在対応するAPIでは標準のgroup columnsを使い、画像bytesを読み込まない。フォルダキーはvolumeと相対パスの組で、同名でもvolumeが違えば別とする。
- 旧API29〜32分岐がコードに残っていても、現在の最低API33より前の製品対応を示すものではない。

## 状態・権限・表示の所有

[PhotoRollScreen](../app/src/main/java/dev/cinematic/p0/photoroll/PhotoRollScreen.kt) が一覧、フィルタ、フォルダ、cursor、アクセス世代と、permission / picker / viewer pending、foreground、取消ownerを持つ。
[CameraRollBrowser](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollBrowser.kt) は渡された状態を表示し、既存callbackへ委譲する。表示統一のために別のViewModelやrepositoryを増設しない。

- `ActivityResultContracts.RequestMultiplePermissions` の結果と復帰時にアクセス世代を更新し、[CameraRollAccess](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollAccess.kt) で最新grantを読み直す。永続grantの新規取得は行わない。
- 一覧の成功・失敗は [CameraRollListingWork](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollListingWork.kt) のticket、query、アクセス世代、画面有効性、取消状態がすべて現在と合う場合だけ採用する。古い失敗も新しい一覧を消してはならない。
- [CameraRollRefresh](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollRefresh.kt) は同じ検索条件・同じアクセス世代のタイルだけを更新中に保持する。背景化で一覧・フォルダ・cursorを破棄し、条件変更後に別集合のタイルを現在の結果として見せない。
- 一覧の位置は `PhotoRollScreen` が `remember` で持つ位置ホルダー `CameraRollPosition`（[CameraRollGrid](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollGrid.kt)。gridの `LazyGridState`、狭い画面用の外側 `ScrollState`、最後に現像したDNGのURI）が持ち、現像中に `CameraRollBrowser` が合成から外れても残す。`rememberSaveable` にはせず、背景化・フォルダ変更・種類変更・権限結果で作り直して先頭から表示する。手動の更新では位置を消さない。
- 現像から戻るときは `canRetainCameraRollOnReturn`（同じアクセス世代・失敗表示なし・項目あり）を満たす場合だけ読み込み済みの一覧を消さず、先頭ページを読み直して `mergeCameraRollReturn` で統合する。読み直した先頭ページを正とし、保持した範囲からはその最後の項目より後ろだけを完全URIの重複排除つきで残し、続きの有無とcursorは保持した側を引き継ぐ。先頭ページが空または続きなしの場合は先頭ページだけにする。最後に現像したDNGが完全には見えていなければ `cameraRollGridIndex`（controls見出しと日付見出しを数えた位置）までスクロールし、見えていれば位置を変えない。「見えている」は、gridのviewportと、狭い画面で画面高のgridを包む外側の縦スクロールの表示領域との交差で判定する（`cameraRollItemShown`）。gridのviewport内にあっても外側の表示領域の外に隠れていれば見えていないものとし、gridのviewport外ならgridを、外側に隠れているだけなら外側（`cameraRollOuterShift` の量）をスクロールする。この確認は保持した一覧の表示時にも行うが、表示要求（`CameraRollReveal`）は戻り後の一覧の確定（統合または失敗表示）まで消さず、確定後に、その項目で測られたレイアウト（`cameraRollGridKeys` と件数・表示中のキーが一致）を待ってもう一度確認する。統合で3列の折り返しが変わり、対象DNGが次の行へ押し出される場合に備えるため。
- 現像の前後送りは `PhotoRollScreen` が [DevelopPhotoStep](../app/src/main/java/dev/cinematic/p0/photoroll/DevelopPhotoStep.kt) の `developStepTargets`（読み込み済みの一覧を `cameraRollDateGroups` の表示順に並べ、DNGだけから現在の写真の前後を求める）で前後のURIを決め、`GpuPhotoRollEditor` へ渡す。gridから開いたDNGだけを対象とし（`fromRoll`。Files・取り込みから開いた場合は対象外）、背景化などで一覧が空になった、または現在の写真を含まない場合は前後なしとする。押せるかは `developStepAllowed`（前面・調整中でない・調整設定の保持中でない・保存の受付中でない）を `DevelopEditorStateHolder.canStep` が表示時と押した時点の両方で確かめる。切替は一覧からの選択と同じ `chooseDng` を通り、`key(selectedUri)` で前の写真の編集画面（GPU owner・取消・一時入力）を破棄して新しい写真を開く。`chooseDng` が `CameraRollPosition.viewed` を更新するため、一覧へ戻ると最後に表示したDNGが表示要求の対象になる。
- `CameraRollAccess.images && videos` なら帯を省略し、それ以外で `selected` があれば部分アクセスの意匠にする。画像/動画の混合状態は `access.description` を保持し、選択のみの場合だけ短い説明にする。UIから `supported` や各操作の有効条件を上書きしない。
- [CameraRollDateGroups](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollDateGroups.kt) は追加日時だけからローカル日付groupを導出し、原本URI・順序を変更しない。件数は取得済み範囲。日付不明や品質制限をモックの値で埋めない。
- 見出し・種類/フォルダ・フッターはBrowser、日付・セル・アクセス説明用headerは [CameraRollGrid](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollGrid.kt) が配置する。狭い高さ/拡大文字では既存の `captureNeedsFullScroll` を使い操作帯もスクロールできる。旧planの「制御部をすべてgrid headerへ」は現行配置ではない。

## サムネイルと選択先

- 可視セルに対して `ContentResolver.loadThumbnail(Size(256, 256), CancellationSignal)` をIO上で呼び、process共通の `Semaphore(2)` で画面再生成をまたいでも最大2件にする。セル離脱・背景化でsignalを取り消す。
- DNGだけ [CameraRollDngThumbnail](../app/src/main/java/dev/cinematic/p0/photoroll/CameraRollDngThumbnail.kt) の限定Orientation補正へ渡す。64MiB以下のmetadata読取り、90/270度と寸法/比率判定、取消・解放の境界はLiving Specに従う。RAW展開や原寸Bitmapは作らない。
- 写真/動画/他RAWの `viewIntent` は同じURIのcollection・volume・公開状態・MIME/種別を再確認し、read-only FDを開けることを確認する。`ACTION_VIEW` には同じURIのClipDataと `FLAG_GRANT_READ_URI_PERMISSION` だけを渡す。
- IOからMainへ戻っても、最新foreground・取消と同期的な退出状態を `CameraRollNavigation` で再確認してからビューアを開く。Backの受理からlifecycle通知までの間も、退出後の起動を許さない。
- DNGは別の `check` 経路へ渡し、公開済みprimary volumeの原本を全バイト識別する。owner packageが一致する場合だけAPP_OWNED、他アプリ/Filesの手動選択はUSER_SELECTED。URIを恒久的なgrantとは扱わない。
- 原本検証から同一coordinator枠・単一claimの既存現像へ渡す。ロールのrepositoryはwriteを持たず、一覧のためのMediaStore insert/deleteやDNGの取り込み・ミラー保存は行わない。

標準APIの根拠: [共有メディアへのアクセス](https://developer.android.com/training/data-storage/shared/media)、[選択的な写真・動画アクセス](https://developer.android.com/about/versions/14/changes/partial-photo-video-access)。

## 合成検証の入口

通常の `lintDebug` / `testDebugUnitTest` / `assembleDebug` / `assembleDebugAndroidTest` と `git diff --check` を変更に応じて実行する。必須CIは既存の [Android checks](../.github/workflows/android.yml) に従い、文書移行で免除しない。

- JVM: `CameraRollMediaTest`（分類・SQL・共通cursor・read-only navigation）、`CameraRollAccessTest`、`CameraRollDateGroupsTest`、`CameraRollRefreshTest`、`CameraRollListingWorkTest`、`CameraRollDngThumbnailTest`。
- 合成画面（戻りの位置保持）: [CameraRollReturnPositionAndroidTest](../app/src/androidTest/java/dev/cinematic/p0/photoroll/CameraRollReturnPositionAndroidTest.kt) は合成の2ページ一覧で、現像中に一覧が合成から外れても読み込み済みの範囲とスクロール位置が残ること、最後に現像したDNGが画面外なら見える位置になること、背景化・種類変更では先頭から表示されること、保持した一覧で先に表示されたDNGが後から統合した先頭ページで次の行へ押し出されても再び見える位置になることを確認する。JVMの `CameraRollRevealTest` は同じ順序（保持した一覧→統合の確定）で表示要求が残ることと、統合前のレイアウトを統合後のものと取り違えないこと、gridのviewport内でも外側スクロールの表示領域の外にあるDNGを見えているとしないことを確認する。合成画面では320×480dpの狭い画面で、画面下端の行の右端のDNGが統合で外側スクロールに隠れる次の行へ押し出されても、再び画面内に見えることも確認する。状態の変化は `PhotoRollScreen` と同じ規則を試験側で再現したもので、provider のDNGを使う画面全体の経路は対象外。
- 前後送り: JVMの `DevelopPhotoStepTest` は、写真・動画・他RAWを飛ばすこと、端で前後なし、Files・取り込み・一覧なし・現在の写真を含まない一覧で前後なし、日付の見出しによる表示順、調整中・調整設定の保持中・保存の受付中・背景で押せないこと、前面保存に渡った後は送れることと、押した時点の確かめ直しを固定する。[DevelopPhotoStepAndroidTest](../app/src/androidTest/java/dev/cinematic/p0/photoroll/DevelopPhotoStepAndroidTest.kt) は実際の編集画面とSurfaceで「前」「次」を10回繰り返し、写真ごとに前のGPUプレビューownerが閉じ、退役の終了確認が通り、GL contextが1つのまま再利用されること、端のボタンが押せないことを確認する。一覧と切替の規則は `PhotoRollScreen` と同じものを試験側で再現したもので、providerの一覧から開く画面全体の経路は対象外。
- 合成画面: [CameraRollBrowserAndroidTest](../app/src/androidTest/java/dev/cinematic/p0/photoroll/CameraRollBrowserAndroidTest.kt) は全面/部分/混合/未許可/非対応、空状態2操作と無効時0回、読込中の空表示抑止・既存タイル保持を合成fixtureで確認する。412×924dp、320×480dp、924×412dp、文字倍率1.3で操作とフッターへの到達を確認する。
- 全面アクセスで省く対象はアクセス帯であり、読込完了後の空一覧中央操作ではない。JVMの LibraryMessagesTest では BANNER / CENTER の fact・action・有効条件を区別し、合成画面では全アクセス形態の空/非空/読込中と、全面/選択アクセスの空一覧操作（有効時1回・無効時0回）を確認する。#462 の期待値修正は製品の権限や表示を変更しない。
- `CameraRollRepositoryAndroidTest` / `CameraRollPermissionsAndroidTest` はprovider・権限側の別試験。合成UIのcallback検証で代替せず、前提と対象端末を読んで個別に選ぶ。一覧/権限/ビューア試験をATD向けUI試験と一括実行しない。

合成画面だけを再実行する場合は、既存の [共通GMD](MANAGED_DEVICES.md) に従い枠の割当、SDK/JDK、共有cache、枠専用AVD保存先を先に確認する。新しい手動AVDやタスク専用AVDは作らない。PowerShellでリポジトリrootから実行する:

```powershell
.\gradlew.bat :app:pixel9aapi37atdDebugAndroidTest --rerun --no-daemon --max-workers=1 `
  "-Pandroid.testInstrumentationRunnerArguments.class=dev.cinematic.p0.photoroll.CameraRollBrowserAndroidTest" `
  "-Pandroid.testInstrumentationRunnerArguments.isolated=true"
```

`--max-workers=1` は別Gradleプロセス同士を排他しない。枠と同時実行の条件は共通GMD手順が正本であり、この文書で変更しない。

この試験はActivity再生成後にも合成fixtureを入れ直し、Viewツリーをソフトウェア描画する。既存PhotoRollActivityを起動してから表示を差し替えるため、起動直後の既存repository読取りが生じる可能性は残る。権限/Files/設定callbackを実操作に接続せず、実写真・RAW現像・共有保存・外部ビューアを検証しない。実際の表示合成・GPU経路・実権限ダイアログ・実機速度/操作感の証拠にはならない。`isolated=true` を実機の安全確認を省くために使わない。

実機では、実際の全面/部分/混合/未許可、復帰後の失効、標準ビューアとFiles、撮影への復帰、縦横と文字拡大、同一集合の更新中表示を対象・条件ごとに確認する。既存の確認済み項目を無条件に再確認対象へ戻さず、必要な残件と結果はIssue/PRを参照する。
