# 採用中の GPU 回帰基準

現行 run: `golden-20261112-131916-51b691ad`、画像 source: `51b691ad561da05dde1c8f9a2e9cde09b2656860`。
#355 の R7 foundation 定義域修正を本人が目視確認した出力です。90 gzip は計9,887,209 bytes。
既存 approve コマンドで目視済み候補からbyte不変コピーし、capture.json / host.json とそのhashを承認に結び付けています。
capture.json の baselineApproved=false は採取時点の不変フィールドであり、現在の採用状態とは別です。

## Mesa 基準（llvmpipe）

Mesa のソフトウェア描画での回帰基準は `mesa-golden-20261218-102733-ac66a08` です（起点は PR #849 の head tree `24ee8408fb42d4f98fca60459d56314b19c7744a`、Mesa 26.2.4-1ubuntu1~26.04.1／LLVM 22.1.2、llvmpipe 未指定）。2026-12-18 に本人が、旧基準（Mesa 26.0.8／LLVM 21）との差（全90件中76件は完全一致、差があった14件も最大1階調・合計45画素）を確認し、新しい基準として受け入れることを承認しました。上の GPU-A の基準とは別の基準で、詳細と承認の経緯は同ディレクトリの README にあります。旧基準 `mesa-golden-20261124-152628-2c13cdb` は削除しました（記録は Git 履歴を参照）。

## 本人確認と対象

[本人に提示した90条件・代表7条件・前後差](https://github.com/reitojike/cinematic-camera/blob/68b703fb00bd2c24a935298db12b32f2a33fe699/docs/r7-foundation-review/51b691ad/README.md) に対して、2026-11-12 に本人は次のように確認しました。

> 目視では問題なく修正されている

続いて今回の対応について:

> わかりました、修正完了と判断します。実際の写真で問題起きたら別途課題として挙げるので、一旦今回の対応はこれでクローズで良い

画像source51b691adと提示資料commit68b703fの対応をapproval.jsonに記録しています。確認専用PNG等は役割を終えたため作業branchから除き、上の固定commitで判断履歴を参照できます。旧基準の採用記録は末尾の固定コミットで参照できます。

## 確認範囲と限界

- 90条件＋帯64/256行の28比較が成功。旧基準に対して13条件だけ変化し、77条件とc020はRGB8完全一致。既知HDR円内のnear-blackは13条件すべて0になりました。強さありでは後段Glow/Mistへ広域に変化が伝播します。
- 新GPU対host CPU数学参考は全90最大1/255、P99=0、9条件byte完全一致。これはhost比較であり、Android全90の資源安全性を示しません。AndroidのR7全tap/cache80条件、新しい端点・自動負EV/手動EVの回帰を別途実測しています。
- 実写真の画質・頻度・実機性能は未確認。本人が実写で問題を認めた場合は別課題として扱います。c020の既存にじみや#352の保存開始問題をこの修正で解決扱いにしません。
- 旧JPEG・保存世代は移行しません。基準採用と製品のマージ/配布は別の段階です。

## 手動比較

```text
python tools/gpu-golden/gpu_golden.py compare docs/gpu-golden-baselines/golden-20261112-131916-51b691ad <new-candidate> <new-report-directory>
```

環境によらず厳密RGB8一致を確認します。環境が変わっても全90条件が全画素一致し、他の必要試験も成功していればHOLDせず進めます。system image・emulator版・ホストGPUドライバーを記録し、出力差がある場合だけ場所と大きさを示して本人確認を得ます。本人確認なしの自動更新・閾値緩和はしません。ツールの旧HOLD出力の扱いは [現行手順](../../tools/gpu-golden/README.md#環境変更時の採否428-本人承認) を参照。GPU/ルック変更PRでは最終clean headで既存90条件を再採取して比較します。今回main同期後の再採取も採用画像の差替えではなく同一性確認に使います。自動Mesa全工程CIやCPU goldenの置換は追加していません。

---

旧基準 golden-20261112-072140-1a6ded41 とその採用記録は削除した。記録は固定コミットを参照: https://github.com/reitojike/cinematic-camera/blob/1864905e6505b787e88b602cf15e10200bc05d88/docs/gpu-golden-baselines/README.md
