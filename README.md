# Muse Link for Amazfit

Amazfit（Zeppアプリ）の健康データと端末の位置情報を、自分の用意した受け口へ定期送信するAndroidアプリ。Museが活動状態（寝ている／起きている／動いている）を把握できるようにするためのもの。

ストア公開はしない。各自でビルドして使う。

## 前提

- Amazfitの時計と、スマホのZeppアプリ
- root化したAndroidスマホ（ZeppのDBを読み取るため）
- 受け口になるサーバー（PHPが動くレンタルサーバーでよい）

## 仕組み

- Zeppアプリの内部DB（平文SQLite）をroot権限で読み取り専用で開く
- 睡眠・歩数・心拍（7001日別バイナリから）・HRVなどを直近分だけJSON化
- 端末の位置情報を添えて、15分ごとに受け口へHTTPSでPOST
- AES-256-GCMで暗号化して送れる（鍵を設定した場合）。サーバー上には暗号文だけが残る
- 読み取りに失敗したとき（再起動直後でrootが拒否されている等）は、位置情報だけの生存信号を送る

鮮度は時計とZeppアプリの同期次第。普段でも10〜30分前の状態を見る形になる。

## ビルド

Gradleは使わず、手作業のパイプライン（aapt2 → javac → d8 → zipalign → apksigner）でビルドする。

必要なもの：

- JDK 17
- Android SDK（platform 34、build-tools 34.0.0）
- 署名用keystore（自分で作る）

```sh
keytool -genkeypair -keystore debug.keystore -alias debug \
  -keyalg RSA -keysize 2048 -validity 10000
JAVA_HOME=/path/to/jdk ANDROID_SDK_ROOT=/path/to/sdk ./build.sh
```

`KEYSTORE` / `KEY_ALIAS` / `KEYSTORE_PASSWORD` で署名まわりを上書きできる。

## 受け口の用意

`receiver-sample.php` を自分のサーバーに置き、`$SECRET` を自分の秘密文字列に書き換える。`.htaccess` のサンプル（`htaccess-sample.txt`）を使うと、`/health-<SECRET>` のようなURLで受けられる。

- 健康データの保持は30日分まで、時計メッセージは直近5件まで（受け口側で自動で切り捨てる）
- データは公開ディレクトリの外に保存される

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
