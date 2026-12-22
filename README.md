# バックカントリー

ゲレンデの外、誰も滑っていない斜面を滑り降りる Android ゲーム。
後ろからは雪崩が迫ってくる。木と岩を避け、旗を集め、ジャンプして
バックフリップを決めながら、できるだけ遠くまで逃げよう。

![画面イメージ](preview.png)

- パッケージ名: `apuri.omoshiroi.bc`
- バージョン: `0.1-test1`（テスト版）
- **権限: 一切なし**（`AndroidManifest.xml` に `uses-permission` が1つも無い）
- ネットワーク・ストレージ・カメラ・マイク・位置情報・通知、全部なし
- 外部ライブラリなし。Android SDK 標準 API のみ、Java 1ファイル
- 対応: Android 8.0 (API 26) 以上、横画面

## 遊び方

| 操作 | できごと |
|---|---|
| タップ | ドロップイン（スタート） |
| 右側を長押し | しゃがんでためる |
| 離す | ジャンプ（ためるほど高く飛ぶ） |
| 空中で長押し | バックフリップ |
| 左側を長押し | ブレーキ（雪煙を上げて減速） |

- 尾根を高速で越えると自然に飛び出す
- 旗を取ると得点、連続で取るとコンボで倍率アップ
- `POWDER` の雪面を通ると加速して得点
- 木・岩への激突や着地失敗で転倒し、雪崩が近づく
- 雪崩は時間が経つほど速くなる。捕まったら終了
- ベスト記録（距離・得点）は端末内にだけ保存される

## インストール

スマホからは DeployGate の配布リンクが簡単です（アカウント不要）。
**[dply.me/cmbft2](https://dply.me/cmbft2)**

または [Releases](https://github.com/roishi2j2-musebot-q/backcountry-ski/releases) から
`bc.apk` をダウンロードして、Android 端末でタップするだけ。
リポジトリ内の `dist/bc.apk` も同じもの。SHA-256 は `dist/SHA256SUMS.txt` を参照。
デバッグキーで署名した APK なので、初回は「提供元不明のアプリ」の許可が要る場合がある。

PC からなら:

```sh
adb install dist/bc.apk
```

## ビルド

Gradle は使わない。`aapt2 + javac + d8` だけで組む。

必要なもの: JDK 17、Android SDK（platform 35 / build-tools 35.0.0）。
`JAVA_HOME` と `ANDROID_SDK_ROOT` を設定するか、
`tools/jdk` と `tools/android-sdk` に置く。

```sh
./build.sh
# -> dist/bc.apk ができ、署名と「権限ゼロ」が検証される
```

## 構成

```
app/src/main/
  AndroidManifest.xml          # 権限宣言なし
  java/apuri/omoshiroi/bc/
    MainActivity.java          # 全部入り（物理演算・描画・雪崩・得点）
  res/                         # アイコン・テーマ・文字列
build.sh                       # ビルド＆検証
dist/bc.apk                    # ビルド済みバイナリ（Release にも添付）
```

## ライセンス

[GNU General Public License v3.0 or later](LICENSE)（GPL-3.0-or-later）
