# Mesa 回帰基準（llvmpipe）

Mesa のソフトウェア描画（llvmpipe）で製品のパイプラインを全90件実行した出力の基準です。GPU-A の基準（`golden-20261112-131916-51b691ad`）とは別の基準であり、Mesa の出力同士の回帰判定に使います。

## 起点と環境

- 起点: PR #849（#848、保存版 Mesa 26.2.4 更新）の head `d1a66e040f391acbb866a43f327afcf7be5e8754`、tree `24ee8408fb42d4f98fca60459d56314b19c7744a`。候補の `host.json` の `sourceCommit` は PR の CI が使う合成コミット `ac66a0837b3138592564c0692b8d7d5fb1463f82` で、tree は head の tree と一致します。
- Mesa: **26.2.4-1ubuntu1~26.04.1**（版を固定した .deb 一式から導入。マニフェストは `tools/gpu-mesa/mesa-debs-manifest.txt`）
- llvmpipe の設定: **未指定**（`LP_NATIVE_VECTOR_WIDTH`、`GALLIUM_OVERRIDE_CPU_CAPS` ともに未設定。renderer の表示は llvmpipe (LLVM 22.1.2, 256 bits)）
- 採取した実行: PR #849 の Android checks、Actions Run ID **50275707389**、候補 runId `baseline-check`、ランナーの CPU は AMD EPYC 9V74 80-Core Processor
- 90ファイルの合計は 9,887,252 bytes です。
- capture.json の baselineApproved=false は採取時点の不変フィールドであり、採用の状態とは別です。採用の記録は approval.json にあります。

## 旧基準との差と承認の経緯

- 旧基準 `mesa-golden-20261124-152628-2c13cdb`（Mesa 26.0.8-1ubuntu0.3／LLVM 21.1.8）との比較（`gpu_golden.py compare`、run 50275707389 の成果物）は `hold` でした。全90件中76件は完全一致し、差があったのは14件（c040, c064, c065, c066, c068, c069, c070, c071, c072, c075, c076, c083, c087, c090）で、いずれも最大1階調（単一チャンネルで ±1）、変更画素は1件あたり1〜8画素、合計45画素でした。
- Mesa の導入・照合・シェーダ回帰テスト自体はすべて成功しており、失敗は基準比較の保留だけでした。差は描画エンジンの版上げ（LLVM 21→22）に伴う丸め差の範囲であり、製品の描画が変わったものではありません。
- 2026-12-18 に本人がこの差を確認し、新しい描画結果を新しい基準として受け入れることを承認しました。これを受け、`gpu_golden.py approve` で候補を byte 不変のまま本ディレクトリへ登録しました。登録後の自己比較は `pass`（全90件完全一致）です。
- 旧基準は削除しました。旧基準の採用記録は Git 履歴を参照してください。

## 使い方

新しい Mesa の候補との比較は、公式ツールで行えます。

```text
python tools/gpu-golden/gpu_golden.py compare docs/gpu-golden-baselines/mesa-golden-20261218-102733-ac66a08 <new-candidate> <new-report-directory>
```

基準の自動更新はしません。出力が変わる場合は、場所と大きさを示して本人の確認を得ます。
