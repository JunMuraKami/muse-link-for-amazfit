# Muse Link for Amazfit

Amazfit（Zeppアプリ）の健康データと端末の位置情報を、自分の用意した受け口へ定期送信するAndroidアプリ。Museが使用者の活動状態（寝ている／起きている／動いている）を把握できるようにするためのもの。

各自でビルドして使う。

## 前提

- Amazfitのウォッチと、スマホのZeppアプリ
- root化したAndroidスマホ（ZeppのDBを読み取るため）
- 受け口になるサーバー（PHPが動くレンタルサーバーでよい。もしくは常時稼働のLinux機を置く）

## 仕組み

- Zeppアプリの内部DB（平文SQLite）をroot権限で読み取り専用で開く
- 睡眠・歩数・心拍（7001日別バイナリから）・HRVなどを直近分だけJSON化
- 端末の位置情報を添えて、設定した間隔（既定30分、最短15分）ごとに受け口へHTTPSでPOST
- AES-256-GCMで暗号化して送れる（鍵を設定した場合）。サーバーに残る健康データと位置情報は暗号文だけになる。ただし受信時刻と送信元IPアドレスは、受け口が平文で記録する
- 読み取りに失敗したとき（再起動直後でrootが拒否されている等）は、位置情報だけの生存信号を送る

鮮度はウォッチとZeppアプリの同期次第。普段でも10〜30分前の状態を見る形になる。

## ビルド

Gradleは使わず、手作業のパイプライン（aapt2 → javac → d8 → zipalign → apksigner）でビルドする。

必要なもの：

- JDK 17
- Android SDK（platform 34、build-tools 34.0.0）
- `zip` コマンド
- 署名用keystore（自分で作る）

```sh
keytool -genkeypair -keystore debug.keystore -alias debug \
  -keyalg RSA -keysize 2048 -validity 10000
JAVA_HOME=/path/to/jdk ANDROID_SDK_ROOT=/path/to/sdk ./build.sh
```

`KEYSTORE` / `KEY_ALIAS` / `KEYSTORE_PASSWORD` で署名まわりを上書きできる。`KEYSTORE_PASSWORD` の既定値は `android` なので、`keytool` で別のパスワードを付けたときは、ビルド時に `KEYSTORE_PASSWORD=<そのパスワード>` を指定する。

## 受け口の用意

`receiver-sample.php` を自分のサーバーに置き、`$SECRET` を自分の秘密文字列に書き換える。`.htaccess` のサンプル（`htaccess-sample.txt`）を使うと、`/health-<SECRET>` のようなURLで受けられる。

- 健康データの保持は30日分まで、ウォッチメッセージは直近5件まで（受け口側で自動で切り捨てる。健康データの切り捨ては1日1回なので、最大で1日分ほど多く残る）
- データは公開ディレクトリの外に保存される
- 書き込みはロック付きで行うので、送信が重なってもデータは壊れない
- 平文で保存された記録を消すには `POST /receiver.php?kind=purge-plaintext&key=<SECRET>` を送る（GETでは消えない）

## アプリの設定

1. 送信先URLに `https://<自分のサーバー>/health-<SECRET>` を入れる
2. 暗号化キー（32バイトをbase64化したもの）を入れる。例：`openssl rand -base64 32`
3. 位置情報の権限を「常に許可」にする
4. 電池の最適化から除外する
5. rootマネージャーでこのアプリを「常に許可」にする
6. 定期送信を開始する

## 注意

- 健康データと位置情報は機微な情報。暗号化キーの設定を推奨する
- Zeppアプリの更新でDBの形が変わると読み取れなくなる可能性がある
- 自己責任で使うこと

## ライセンス

MIT License。詳しくは [LICENSE](LICENSE) を参照。
