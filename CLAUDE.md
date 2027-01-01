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

## Git と CI/CD
- CI/CD の仕様は docs/order-api-cicd.md にある
- main に直接 push しない。feature ブランチから Pull Request を出す
- 次の操作は実行前に確認を取る: リポジトリの作成、AWS の土台の作成、Deploy の実行
- API の URL、AWS アカウント ID、ARN を、コミット・README・Pull Request に書かない
- samconfig.toml をコミットしない
