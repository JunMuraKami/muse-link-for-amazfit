# AIエージェント向けセットアップ手順

このリポジトリは、MuseのようなAIエージェントがユーザーのために作業することを想定している。エージェントはこの手順で、受け口の設置からアプリのビルド、動作確認まで進められる。

関連リポジトリ：

- 健康データ送信（スマホアプリ）：muse-link-for-amazfit（このリポジトリ）
- ウォッチからのメッセージ（Zepp OSミニプログラム）：[muse-chat-for-amazfit](https://github.com/JunMuraKami/muse-chat-for-amazfit)

## 全体像

```text
Amazfit ──同期──> Zeppアプリ（スマホ）
                     │ rootでDB読み取り
                     ▼
              Muse Link（スマホアプリ）
                     │ 設定した間隔ごと（既定30分、最短15分）、AES-256-GCM暗号化、HTTPS POST
                     ▼
              受け口（レンタルサーバーのPHP）
                     │ 暗号文のまま保存（健康30日／メッセージ直近5件）
                     ▼
              AIエージェントが定期確認して復号
```

ウォッチメッセージも同じ受け口に届く。エージェント側に直接知らせる入口（ウェブフック）は通常ないので、エージェントが1分ごとに件数だけ確認し、増えたときだけ本文を読む形が軽い。保険として15分ごとの確認も置くと取りこぼしにくい。

## 手順

### 1. 秘密文字列と暗号化キーを作る

```sh
openssl rand -hex 8        # 受け口URLの秘密文字列
openssl rand -base64 32    # AES-256-GCMの鍵
```

- 鍵はアプリ側とエージェント側で共有する。リポジトリや公開場所には置かない
- サーバー上に残るのは暗号文だけにする（平文を置かない）

### 2. 受け口を設置する

1. `receiver-sample.php` の `$SECRET` を秘密文字列に書き換える
2. 公開ディレクトリに `receiver.php` として置く（例：`pub/clara/receiver.php` ではなく、各自の構成に合わせる）
3. `$DATA_DIR` が公開ディレクトリの外を指すよう調整する
4. `.htaccess` サンプルを使うと `/health-<SECRET>` `/message-<SECRET>` のURLで受けられる
5. 確認：`GET /ping` が `{"ok":true}`、間違った秘密文字列では404になること

### 3. スマホアプリをビルドしてインストールする

READMEの「ビルド」「アプリの設定」のとおり。要点：

- root化したスマホが前提。rootマネージャーでアプリを「常に許可」にする
  - 再起動後、画面ロックを解除しない時間が長いとrootが拒否されたままになる。その間は位置情報だけの生存信号が届く
- 位置情報は「常に許可」、電池の最適化から除外する
- 送信先URLと暗号化キーをアプリに入れる

### 4. ウォッチアプリをビルドしてインストールする

[muse-chat-for-amazfit](https://github.com/JunMuraKami/muse-chat-for-amazfit) の AGENTS.md（エージェント向けのビルド手順）と README のとおり。要点：

- `app-side/secrets.js` に送信先URL・フォールバックURL・鍵を入れる（git管理外）
- `app.json` の `appId` は各自のZepp開発者アカウントのものに変える
- 開発者モードでウォッチにインストールする

### メール経由フォールバック（MacroDroid）の設定

直接送信に失敗したときの保険として、スマホ内MacroDroidからメールで転送する形を用意できる。ウォッチアプリの `FALLBACK_URL` は `http://127.0.0.1:8080/muse-message-<ランダムな文字列>` の形にする。

1. MacroDroidで「マクロを追加」
2. 先にローカル変数を作る：文字列型、名前は `body`（初期値は空）
3. トリガー →「HTTPサーバー」→ ポート `8080`、パス `muse-message-<ランダムな文字列>`（FALLBACK_URLと一致させる）
   - アクセスを許可するIPは `127.0.0.1` のみにする（外部からの送信を防ぐ）
   - リクエスト本文の保存先に変数 `body` を指定する
4. アクション →「メールを送信」
   - 宛先：自分のMuseのメールアドレス
   - 件名：`ウォッチメッセージ`
   - 本文：`{lv=body}`（ウォッチから届いた本文がそのまま入る）
5. マクロに名前を付けて保存（例：ウォッチメッセージ転送）

注意：

- MacroDroidは電池の最適化から除外しておく（バックグラウンドで止まるため）
- メール経由は平文になる。直接送信（暗号化）が主で、こちらは保険
- 直接送信が遅れて両方に届くことがある。読む側で本文の `ts` を見て重複を除く
- メールは数分遅れることがある

### 5. エージェント側の読み取り

受け口の読み戻し（秘密文字列が必要）：

- 最新の健康データ：`GET /receiver.php?kind=latest&key=<SECRET>`
- ウォッチメッセージ：`GET /receiver.php?kind=messages&since=<seq>&key=<SECRET>`
  - `count` は通し番号（seq）の最大値。保持件数を切り捨てても番号は進み続けるので、`since` に前回の `count` を渡せば新着だけ取れる

復号（Node.js、鍵はファイルから読む）：

```js
const crypto = require("crypto");
function decrypt(payload, keyB64) {
  if (!payload || payload.enc !== "aes-256-gcm") return payload;
  const key = Buffer.from(keyB64, "base64");
  const iv = Buffer.from(payload.iv, "base64");
  const data = Buffer.from(payload.data, "base64");
  const decipher = crypto.createDecipheriv("aes-256-gcm", key, iv);
  decipher.setAuthTag(data.subarray(data.length - 16));
  return JSON.parse(Buffer.concat([
    decipher.update(data.subarray(0, data.length - 16)),
    decipher.final(),
  ]).toString("utf8"));
}
```

健康データの主な項目：`sleep_summary`（睡眠要約）、`activity.steps_last_10min` / `steps_last_60min`、`heart_rate.latest_jst` / `latest_bpm`、`location`（位置情報。表示・保存は最小限に）。

## 判断のしかた

- 鮮度はウォッチとZeppアプリの同期次第。普段でも10〜30分前の状態を見る形になる。「今」の判断はその前提で
- 睡眠記録はZeppが新しいデータで書き直す。睡眠記録だけでは「その時刻まで寝ていた」ことしか分からない。今寝ているかは、歩数・心拍・データの新しさ・メッセージの有無を組み合わせて、その時に判断する。判断結果は保持しない（起きてから数十分でZeppが正しい睡眠データに書き直す）
- 送信が45分以上止まったら一度だけ知らせ、復旧したら一度だけ知らせる、くらいがちょうどいい

## 落とし穴

- アプリ側のroot実行環境では `/data/data` が見えないことがある（マウント名前空間）。このアプリは共有する方法に切り替えて対処済み
- ZeppのDBは平文SQLiteだが、アプリ更新で形が変わる可能性がある
- 分単位心拍（sampleType 12001）は数時間遅れる。新しい心拍は日別バイナリ（7001、1440分×8バイト）の各分の4バイト目にある
- 健康データと位置情報は機微な情報。暗号化、保持期間の制限、位置情報の非表示を守る
- 秘密文字列はURLに含まれるため、サーバーのアクセスログには残る。ログにURLをそのまま残さない

## 動作確認チェックリスト

- [ ] 受け口の `/ping` が応答し、間違った秘密文字列は404
- [ ] スマホアプリから「今すぐ送信」で暗号化レコードが届き、復号できる
- [ ] 定期送信（設定した間隔ごと）が続いている
- [ ] ウォッチから音声入力で送った文が受け口に届き、復号できる
- [ ] 直接送信を止めた状態で、メール経由のフォールバックが届く
