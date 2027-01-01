# 注文受付 API 実装仕様書

Claude Code に実装してもらうための仕様書。API Gateway、Lambda、SQS、DynamoDB を使い、「非同期処理」と「冪等性」を両立した注文受付 API を作る。

## 1. 進め方のルール（最初に読むこと）

1. 「9. 実装フェーズ」の順に進める。**1フェーズ終わるごとに止まり**、結果を報告して確認を待つ。
2. 各フェーズの完了条件は、実際にコマンドを実行して確かめる。実行できなかったものは「未確認」と報告する。
3. 次の操作は、**実行前に必ず確認を取る**。
   - `sam deploy`、`sam delete` など、AWS 上のリソースを作成・変更・削除する操作
   - この仕様書にない AWS サービスやライブラリの追加
4. AWS の認証情報をファイルやコードに書かない。`aws sts get-caller-identity` が失敗したら、ログインを依頼して待つ。
5. ライブラリのバージョンは、記憶で書かずに Maven Central で最新の安定版を確認する。
6. 仕様の矛盾や不足に気づいたら、推測で進めずに質問する。
7. 作者は Java の開発者で、AWS を手を動かして学んでいる。設計上の理由があるコードには「なぜそうするか」を日本語コメントで短く残す。

## 2. 作るもの

```
クライアント
  │ POST /orders（Idempotency-Key 付き）
  ▼
API Gateway (HTTP API)
  ▼
受付 Lambda ──▶ SQS ──▶ 処理 Lambda ──▶ DynamoDB（注文・在庫）
  │              │
  │ 202 を        └─ 5回失敗したら DLQ へ
  ▼ すぐ返す
クライアント ── GET /orders/{orderId} ──▶ 照会 Lambda ──▶ DynamoDB（注文）
```

守りたい性質は次の3つ。

- **待たせない**：受付 Lambda は入力チェックと SQS への送信だけを行い、すぐ 202 を返す。
- **二重に処理しない**：同じ注文が何回届いても、在庫は1回分しか減らない。
- **失敗を失わない**：処理できなかったメッセージは DLQ に残り、後で調査と再実行ができる。

### 今回作らないもの

画面、決済、メール送信、注文キャンセル、商品管理、注文順序の保証（FIFO キュー）、CORS 設定。

## 3. 技術構成

| 項目 | 採用するもの | 理由 |
|---|---|---|
| 言語 | Java 25 | Lambda の対応ランタイム |
| フレームワーク | なし（素の Lambda ハンドラー） | 起動を軽くし、Lambda の動きを理解しやすくする |
| ビルド | Maven（1モジュール、ハンドラー3つ） | 受付・照会・処理でモデルを共有する |
| インフラ定義 | AWS SAM | Lambda、API、SQS を短く書ける |
| AWS SDK | AWS SDK for Java 2.x（BOM で管理） | 1.x は使わない |
| JSON | Jackson | |
| テスト | JUnit 5、Mockito、Testcontainers（`amazon/dynamodb-local`） | 条件付きトランザクションを本物に近い環境で確かめる |
| リージョン | `ap-northeast-1` | |

必要なツール：JDK 25、Maven、AWS CLI、SAM CLI、Docker（Testcontainers 用）。

### ディレクトリ構成

```
.
├── CLAUDE.md
├── template.yaml
├── docs/order-api-spec.md        # このファイル
├── scripts/verify.sh             # デプロイ後の動作確認
└── app/
    ├── pom.xml
    └── src/
        ├── main/java/com/example/order/
        │   ├── AcceptOrderHandler.java    # 受付
        │   ├── GetOrderHandler.java       # 照会
        │   ├── ProcessOrderHandler.java   # SQS の受信とバッチ処理
        │   ├── OrderProcessor.java        # 冪等性を含む業務処理
        │   ├── OrderValidator.java
        │   └── OrderMessage.java / OrderItem.java   # record
        └── test/java/com/example/order/
```

ハンドラーには AWS とのやり取りだけを書き、判断は `OrderProcessor` と `OrderValidator` に置く。

## 4. API 仕様

### POST /orders

| ヘッダー | 必須 | 内容 |
|---|---|---|
| `Idempotency-Key` | ○ | UUID。**注文画面を開いた時点でクライアントが作り**、再送時も同じ値を送る。この値をそのまま `orderId` として使う |
| `Content-Type` | ○ | `application/json` |

```json
{
  "items": [
    { "productId": "P001", "quantity": 2 },
    { "productId": "P002", "quantity": 1 }
  ]
}
```

| 状況 | ステータス | 本文 |
|---|---|---|
| 受付成功（同じキーの再送も同じ） | 202 | `{"orderId":"...","status":"ACCEPTED"}` |
| 入力エラー | 400 | `{"code":"INVALID_REQUEST","message":"..."}` |
| SQS への送信失敗 | 503 | `{"code":"TEMPORARILY_UNAVAILABLE","message":"..."}` |

入力チェック：

- `Idempotency-Key` が UUID 形式である
- `items` は 1〜20 件
- `productId` は `^[A-Z0-9]{1,20}$`
- `quantity` は 1〜99 の整数
- 同じ `productId` が重複していない（DynamoDB の1トランザクションでは、同じ項目を2回更新できないため）

実装上の注意：HTTP API ではヘッダー名が小文字になる（`idempotency-key`）。本文は `isBase64Encoded` が `true` の場合がある。

### GET /orders/{orderId}

| 状況 | ステータス | 本文 |
|---|---|---|
| 処理済み | 200 | `{"orderId":"...","status":"COMPLETED","items":[...]}` |
| 在庫不足など | 200 | `{"orderId":"...","status":"REJECTED","reason":"STOCK_UNAVAILABLE","items":[...]}` |
| 未処理、または存在しない | 404 | `{"code":"ORDER_NOT_FOUND","message":"..."}` |

**受付時に注文を DynamoDB へ書かないのは意図した設計。** DynamoDB と SQS の両方に書くと、片方だけ成功した場合に不整合が起きる。そのため、202 を受け取ったクライアントは、404 を「まだ処理中」とみなして数秒おきに再確認する。

## 5. データ設計

### SQS メッセージ

```json
{ "orderId": "UUID", "items": [ { "productId": "P001", "quantity": 2 } ] }
```

`items` は `productId` の昇順に並べてから送る（内容の比較をしやすくするため）。

### DynamoDB

| テーブル | パーティションキー | その他の属性 |
|---|---|---|
| Orders | `orderId` (S) | `status`（`COMPLETED` / `REJECTED`）、`reason`、`items`、`processedAt` |
| Stock | `productId` (S) | `stockCount` (N) |

- Orders テーブルが「処理済みの記録」を兼ねる。冪等性専用のテーブルは作らない。
- Orders に TTL を付けない。記録が消えると、その後に届いた重複を検知できなくなる。
- `status` と `items` は DynamoDB の予約語。式の中で使う場合は `ExpressionAttributeNames` を使う。

## 6. 冪等性の実装（最重要）

**注文の記録と在庫の更新を、1つの `TransactWriteItems` で行う。** 別々に行うと、間で失敗したときに「在庫だけ減った」「記録だけ残って在庫が減っていない」という状態になる。

| 順番 | 書き込み | 条件 |
|---|---|---|
| 先頭（index 0） | Orders に `COMPLETED` で Put | `attribute_not_exists(orderId)` |
| 2番目以降 | Stock の `stockCount` を減らす Update | `stockCount >= :quantity` |

失敗の理由は `cancellationReasons()` に書き込みと同じ順番で入る。**次の順で判定する。順番を変えないこと。**

```java
Result process(OrderMessage order) {
    List<TransactWriteItem> writes = new ArrayList<>();
    writes.add(putOrder(order));                 // 必ず先頭（index 0）に置く
    order.items().forEach(item -> writes.add(decreaseStock(item)));

    try {
        dynamoDb.transactWriteItems(r -> r.transactItems(writes));
        return Result.COMPLETED;
    } catch (TransactionCanceledException e) {
        List<String> codes = e.cancellationReasons().stream()
            .map(CancellationReason::code).toList();

        // 1. 注文番号が記録済み → 重複。何もしない
        if (CHECK_FAILED.equals(codes.get(0))) return Result.DUPLICATE;

        // 2. 競合やスロットリングなどの一時的な失敗 → 例外を投げて SQS に再配信させる
        boolean temporary = codes.stream()
            .anyMatch(c -> !"None".equals(c) && !CHECK_FAILED.equals(c));
        if (temporary) throw e;

        // 3. 在庫不足または商品なし → 再試行しても直らないので REJECTED で確定
        return reject(order);
    }
}
```

`CHECK_FAILED` は `"ConditionalCheckFailed"`。

- 重複の判定を最初に行うのは、1回目で在庫が 0 になった後に重複が届くと、先頭と在庫の**両方**が条件エラーになるため。在庫を先に見ると、成功した注文を在庫不足と誤判定する。
- `reject()` は Orders に `REJECTED` を Put する。ここにも `attribute_not_exists(orderId)` を付け、`ConditionalCheckFailedException` なら `DUPLICATE` を返す。
- 在庫不足で `REJECTED` になった注文は、後で在庫が増えても結果を変えない。
- 同じ `orderId` で `items` が異なる場合は、**先に処理した方を正**とする。Put に `returnValuesOnConditionCheckFailure(ALL_OLD)` を付けて既存の `items` と比べ、違えば警告ログを出す。
- 「先に GetItem で存在を確認してから書く」方式は使わない。2つの Lambda が同時に確認すると、両方とも処理してしまう。

## 7. SQS と失敗時の扱い

| 設定 | 値 | 理由 |
|---|---|---|
| 処理 Lambda のタイムアウト | 15 秒 | |
| 可視性タイムアウト | 90 秒 | Lambda のタイムアウトの6倍以上にする。**片方を変えたら、もう片方も見直す** |
| `maxReceiveCount` | 5 | 一時的な失敗で、すぐ DLQ に送られるのを防ぐ |
| バッチサイズ | 10 | |
| `FunctionResponseTypes` | `ReportBatchItemFailures` | 失敗したメッセージだけを再配信させる |
| `MaximumConcurrency` | 5 | 学習用に同時実行数を抑える |

処理 Lambda はメッセージを1件ずつ処理し、結果を次のように扱う。

| 結果 | 扱い |
|---|---|
| `COMPLETED` / `REJECTED` / `DUPLICATE` | 成功。SQS から削除される |
| 一時的な失敗（例外） | その `messageId` を `batchItemFailures` に入れて返す |
| JSON が壊れている | 同上。5回失敗した後に DLQ へ移る |

1件の失敗で残りの処理を止めない。例外をハンドラーの外へ投げると、**バッチ全体が再配信される**ので注意する。

### ログ

JSON 形式で、`orderId`、`messageId`、`result` を必ず出す。リクエスト本文の全体はログに出さない。

## 8. template.yaml（土台）

```yaml
AWSTemplateFormatVersion: '2010-09-09'
Transform: AWS::Serverless-2016-10-31

Globals:
  Function:
    Runtime: java25
    Architectures: [arm64]
    MemorySize: 1024
    CodeUri: app/
    LoggingConfig:
      LogFormat: JSON
      LogGroup: !Ref AppLogGroup

Resources:
  AppLogGroup:
    Type: AWS::Logs::LogGroup
    Properties:
      RetentionInDays: 14

  OrderHttpApi:
    Type: AWS::Serverless::HttpApi
    Properties:
      DefaultRouteSettings:
        ThrottlingRateLimit: 5
        ThrottlingBurstLimit: 10

  AcceptOrderFunction:
    Type: AWS::Serverless::Function
    Properties:
      Handler: com.example.order.AcceptOrderHandler::handleRequest
      Timeout: 10
      Environment:
        Variables:
          ORDER_QUEUE_URL: !Ref OrderQueue
      Policies:
        - SQSSendMessagePolicy:
            QueueName: !GetAtt OrderQueue.QueueName
      Events:
        PostOrder:
          Type: HttpApi
          Properties:
            ApiId: !Ref OrderHttpApi
            Method: POST
            Path: /orders

  GetOrderFunction:
    Type: AWS::Serverless::Function
    Properties:
      Handler: com.example.order.GetOrderHandler::handleRequest
      Timeout: 10
      Environment:
        Variables:
          ORDERS_TABLE: !Ref OrdersTable
      Policies:
        - Statement:
            - Effect: Allow
              Action: dynamodb:GetItem
              Resource: !GetAtt OrdersTable.Arn
      Events:
        GetOrder:
          Type: HttpApi
          Properties:
            ApiId: !Ref OrderHttpApi
            Method: GET
            Path: /orders/{orderId}

  ProcessOrderFunction:
    Type: AWS::Serverless::Function
    Properties:
      Handler: com.example.order.ProcessOrderHandler::handleRequest
      Timeout: 15
      Environment:
        Variables:
          ORDERS_TABLE: !Ref OrdersTable
          STOCK_TABLE: !Ref StockTable
      Policies:
        - Statement:
            - Effect: Allow
              Action: dynamodb:PutItem
              Resource: !GetAtt OrdersTable.Arn
            - Effect: Allow
              Action: dynamodb:UpdateItem
              Resource: !GetAtt StockTable.Arn
      Events:
        OrderMessages:
          Type: SQS
          Properties:
            Queue: !GetAtt OrderQueue.Arn
            BatchSize: 10
            FunctionResponseTypes: [ReportBatchItemFailures]
            ScalingConfig:
              MaximumConcurrency: 5

  OrderQueue:
    Type: AWS::SQS::Queue
    Properties:
      VisibilityTimeout: 90            # ProcessOrderFunction の Timeout（15秒）の6倍
      SqsManagedSseEnabled: true
      RedrivePolicy:
        deadLetterTargetArn: !GetAtt OrderDlq.Arn
        maxReceiveCount: 5

  OrderDlq:
    Type: AWS::SQS::Queue
    Properties:
      MessageRetentionPeriod: 1209600  # 14日
      SqsManagedSseEnabled: true

  OrdersTable:
    Type: AWS::DynamoDB::Table
    Properties:
      BillingMode: PAY_PER_REQUEST
      AttributeDefinitions:
        - { AttributeName: orderId, AttributeType: S }
      KeySchema:
        - { AttributeName: orderId, KeyType: HASH }

  StockTable:
    Type: AWS::DynamoDB::Table
    Properties:
      BillingMode: PAY_PER_REQUEST
      AttributeDefinitions:
        - { AttributeName: productId, AttributeType: S }
      KeySchema:
        - { AttributeName: productId, KeyType: HASH }

  DlqAlarm:
    Type: AWS::CloudWatch::Alarm
    Properties:
      AlarmDescription: 処理できなかった注文が DLQ にある
      Namespace: AWS/SQS
      MetricName: ApproximateNumberOfMessagesVisible
      Dimensions:
        - { Name: QueueName, Value: !GetAtt OrderDlq.QueueName }
      Statistic: Maximum
      Period: 60
      EvaluationPeriods: 1
      Threshold: 1
      ComparisonOperator: GreaterThanOrEqualToThreshold
      TreatMissingData: notBreaching

Outputs:
  ApiUrl:
    Value: !Sub https://${OrderHttpApi}.execute-api.${AWS::Region}.${AWS::URLSuffix}
  OrderQueueUrl:
    Value: !Ref OrderQueue
  OrderDlqUrl:
    Value: !Ref OrderDlq
  OrdersTableName:
    Value: !Ref OrdersTable
  StockTableName:
    Value: !Ref StockTable
```

権限は上の範囲にとどめる。`*` や `DynamoDBCrudPolicy` に広げない。

## 9. 実装フェーズ

### フェーズ 0：準備

- 必要なツールとバージョンを確認する。
- 「11. CLAUDE.md の内容」で `CLAUDE.md` を作る。
- `git init` と `.gitignore`（`target/`、`.aws-sam/`、`.env`）を用意する。

**完了条件**：ツールの一覧と不足しているものを報告した。

### フェーズ 1：業務処理とテスト（AWS 不要）

- `OrderValidator`、`OrderProcessor`、3つのハンドラーを実装する。
- 「10. テスト」の T1〜T10 を書く。T1〜T7 は DynamoDB Local を使い、モックで済ませない。

**完了条件**：`mvn -f app/pom.xml verify` が成功し、T1〜T10 がすべて通る。

### フェーズ 2：デプロイ

- `template.yaml` を作り、`sam validate --lint` と `sam build` を通す。
- **確認を取ってから** `sam deploy --guided` を実行する。

この時点の API には**認証がない**。URL を公開せず、確認が終わったら `sam delete` で消すか、続けてフェーズ 4 に進む。`sam deploy --guided` では認証なしの警告が出るので、承知のうえで進めてよいか確認する。

**完了条件**：スタックの作成が成功し、Outputs の値を報告した。

### フェーズ 3：AWS 上での動作確認

`scripts/verify.sh` を作り、次を順に確かめる。

1. Stock に `P001` を在庫 10 で登録する。
2. `POST /orders` で `P001` を 2 個注文し、202 が返る。
3. `GET /orders/{orderId}` が `COMPLETED` になり、在庫が 8 になる。
4. 同じ `Idempotency-Key` でもう一度 POST する。**在庫は 8 のまま**。
5. 同じメッセージを SQS に直接2回送る。在庫は1回分だけ減る。
6. 在庫を超える数を注文し、`REJECTED` になる。在庫は変わらない。
7. SQS に壊れた JSON を送り、DLQ に移ることを確かめる。90秒 × 5回のため、**8分ほどかかる**。

**完了条件**：7項目の結果を表で報告した。

### フェーズ 4：発展（希望したものだけ行う）

| 内容 | 要点 |
|---|---|
| Cognito 認証 | HTTP API の JWT オーソライザーを使う。`sub` を `userId` として SQS メッセージと Orders に保存する。照会で他人の注文なら、403 ではなく 404 を返す |
| 起動の高速化 | 受付と照会に SnapStart（`SnapStart` と `AutoPublishAlias`）を設定し、有効化の前後で応答時間を比べる |
| アラーム通知 | `DlqAlarm` に SNS のメール通知を付ける |
| CI | GitHub Actions でテストと `sam validate --lint` を実行する |

## 10. テスト

| ID | 条件 | 期待する結果 |
|---|---|---|
| T1 | 在庫 10、2個注文 | `COMPLETED`、在庫 8 |
| T2 | T1 と同じ注文をもう一度処理 | `DUPLICATE`、在庫 8 のまま |
| T3 | 在庫 8、8個注文を2回処理 | 1回目 `COMPLETED`、2回目 `DUPLICATE`。`REJECTED` にならない |
| T4 | 2商品のうち片方が在庫不足 | `REJECTED`。**もう片方の在庫も減らない** |
| T5 | 存在しない商品を注文 | `REJECTED` |
| T6 | `REJECTED` の後に在庫を増やし、同じ注文を再処理 | `DUPLICATE`、注文は `REJECTED` のまま |
| T7 | 同じ注文を10スレッドで同時に処理 | 在庫は1回分だけ減る。一時的な失敗の例外は再試行してよい |
| T8 | 3件のうち2件目だけ失敗するバッチ | 2件目の `messageId` だけを返し、1件目と3件目は処理済み |
| T9 | 壊れた JSON を含むバッチ | その1件だけを失敗として返す |
| T10 | 入力チェックの各条件（境界値を含む） | 仕様どおり 400 または 202。400 のときは SQS に送らない |

## 11. CLAUDE.md の内容

```markdown
# 注文受付 API

仕様は docs/order-api-spec.md にある。実装や変更の前に該当する章を読むこと。

## コマンド
- テスト: `mvn -f app/pom.xml verify`（Docker が必要）
- テンプレート検証: `sam validate --lint`
- ビルド: `sam build`

## 必ず守ること
- `sam deploy` と `sam delete` は、実行前に確認を取る
- 注文の記録と在庫の更新は、1つの TransactWriteItems で行う
- トランザクション失敗の判定順は「重複 → 一時的な失敗 → 在庫不足」
- 処理 Lambda の Timeout を変えたら、SQS の VisibilityTimeout も6倍以上に直す
- IAM 権限を `*` に広げない
- 認証情報をファイルに書かない
```

## 12. 片付け

AWS の利用料がかかるため、使い終わったら確認を取って `sam delete` を実行する。DynamoDB のデータも消える。
