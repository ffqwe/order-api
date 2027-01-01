# 注文受付 API：CI/CD 追加仕様書

`docs/order-api-spec.md` に CI/CD を足すための仕様書。Claude Code は、先に `order-api-spec.md` を読み、そのあとにこのファイルを読むこと。**内容が食い違う場合は、このファイルを優先する。**

## 1. 全体像

| 段階 | きっかけ | 行うこと | いつから |
|---|---|---|---|
| CI | Pull Request、main への push | テスト（T1〜T10）、`sam validate --lint` | フェーズ 1 から |
| CD | GitHub の画面で手動実行 | CI と同じテスト → ビルド → 承認 → AWS へデプロイ | フェーズ 3 が終わってから |

```
feature ブランチ ─▶ Pull Request ─▶ CI ─▶ main にマージ
                                              │
                        手動で Deploy を実行 ◀─┘
                              │
                     CI ─▶ 承認 ─▶ OIDC で認証 ─▶ sam deploy
```

**デプロイを自動にしない理由**：使い終わったら `sam delete` で消す前提のため。main への push で自動デプロイすると、消したはずの環境が作り直され、料金がかかる。

## 2. 元の仕様書への変更点

| フェーズ | 変更 |
|---|---|
| 0 準備 | GitHub に公開リポジトリ `order-api` を作る（3章）。`.gitignore` に `samconfig.toml` を足す |
| 1 業務処理とテスト | `template.yaml`（元の仕様書の8章）と `.github/workflows/ci.yml`（4章）も、このフェーズで置く。作業は `feature/phase1` ブランチで行い、Pull Request を出す。**完了条件に「Pull Request の CI がすべて成功」を足す** |
| 2 デプロイ | 手元から `sam deploy --guided` を行う点は同じ。**スタック名は必ず `order-api` にする**（CD のロールが、この名前のスタックだけを許可するため） |
| 3 動作確認 | `scripts/verify.sh` に API の URL を直接書かない。スタックの Outputs から取得する |
| C（新規） | 5章の CD を追加する。フェーズ 3 の確認が終わってから始める |
| 4 発展 | 「CI」の行は不要になる |

`samconfig.toml` をコミットしないのは、手元の設定（`resolve_s3` など）が、CD で渡す設定とぶつかるため。

## 3. リポジトリの作り方

1. **確認を取ってから**、`gh repo create order-api --public --source . --push` で作る。最初のコミットは `docs/`、`CLAUDE.md`、`.gitignore` だけにする。
2. CI が1回動いたあとで、main を保護する（Settings → Rules → Rulesets）。
   - Pull Request を必須にする（承認の必要数は 0。1人で開発するため）
   - 必須のチェックに `test` と `template` を指定する
   - force push と削除を禁止する

コミットとPull Requestは機能ごとに分ける。1つの大きなコミットにまとめない。

## 4. CI：`.github/workflows/ci.yml`

```yaml
name: CI

on:
  pull_request:
  push:
    branches: [main]
  workflow_call:          # deploy.yml からも同じテストを呼び出す

permissions:
  contents: read

concurrency:
  group: ci-${{ github.workflow }}-${{ github.ref }}
  cancel-in-progress: true   # 続けて push したら、古い実行を止める

jobs:
  test:
    name: test
    runs-on: ubuntu-latest
    timeout-minutes: 15
    steps:
      - uses: actions/checkout@v7
      - uses: actions/setup-java@v6
        with:
          distribution: temurin
          java-version: '25'
          cache: maven
          cache-dependency-path: app/pom.xml

      # DynamoDB Local は Testcontainers が起動する（ランナーに Docker が入っている）
      - name: ビルドとテスト（T1〜T10）
        run: mvn -B -f app/pom.xml verify

      - name: 失敗したときだけテスト結果を保存
        if: failure()
        uses: actions/upload-artifact@v7
        with:
          name: test-reports
          path: app/target/surefire-reports
          retention-days: 7

  template:
    name: template
    runs-on: ubuntu-latest
    timeout-minutes: 10
    steps:
      - uses: actions/checkout@v7
      - uses: aws-actions/setup-sam@v3
      - name: テンプレートの検証（AWS の認証は不要）
        run: sam validate --lint --template template.yaml --region ap-northeast-1
```

- AWS の認証情報は使わない。テストの DynamoDB は、Testcontainers が実行環境の中に立てる。
- T1〜T10 が1つでも失敗したら、マージできない状態になる。
- 実行時に各アクションの新しいメジャーバージョンが出ていれば、変更点を確認してから上げる。

## 5. CD（フェーズ C）

アクセスキーは作らない。GitHub が実行のたびに発行する短時間のトークン（OIDC）で、AWS のロールを引き受ける。

ロールは2つに分ける。

| ロール | 使う人 | できること |
|---|---|---|
| DeployRole | GitHub Actions | `order-api` スタックの変更を依頼する。Lambda や DynamoDB は直接触れない |
| CfnExecutionRole | CloudFormation | 名前が `order-api-` で始まるリソースを作成・変更・削除する |

### 5.1 AWS 側の土台：`infra/github-oidc.yaml`

> **このファイルの IAM ポリシーは、実際の AWS では未検証。** 構文チェック（cfn-lint）だけを通してある。作成する前に、必ず次の手順 2 を行うこと。

```yaml
AWSTemplateFormatVersion: '2010-09-09'
Description: GitHub Actions から order-api をデプロイするための土台（最初に1回だけ作る）

Parameters:
  GitHubOwner:
    Type: String
  GitHubOwnerId:
    Type: String
    AllowedPattern: '^[0-9]+$'
  GitHubRepo:
    Type: String
    Default: order-api
  GitHubRepoId:
    Type: String
    AllowedPattern: '^[0-9]+$'
  CreateOidcProvider:
    Type: String
    AllowedValues: ['true', 'false']
    Default: 'true'
    Description: GitHub の OIDC プロバイダーが AWS アカウントに既にあれば false

Conditions:
  ShouldCreateProvider: !Equals [!Ref CreateOidcProvider, 'true']

Resources:
  GitHubOidcProvider:
    Type: AWS::IAM::OIDCProvider
    Condition: ShouldCreateProvider
    Properties:
      Url: https://token.actions.githubusercontent.com
      ClientIdList: [sts.amazonaws.com]

  ArtifactBucket:
    Type: AWS::S3::Bucket
    Properties:
      PublicAccessBlockConfiguration:
        BlockPublicAcls: true
        BlockPublicPolicy: true
        IgnorePublicAcls: true
        RestrictPublicBuckets: true
      LifecycleConfiguration:
        Rules:
          - Id: delete-old-artifacts
            Status: Enabled
            ExpirationInDays: 30

  # GitHub Actions が使うロール。変更の依頼だけができ、リソースは直接触れない
  DeployRole:
    Type: AWS::IAM::Role
    Properties:
      MaxSessionDuration: 3600
      AssumeRolePolicyDocument:
        Version: '2012-10-17'
        Statement:
          - Effect: Allow
            Principal:
              Federated: !Sub arn:${AWS::Partition}:iam::${AWS::AccountId}:oidc-provider/token.actions.githubusercontent.com
            Action: sts:AssumeRoleWithWebIdentity
            Condition:
              StringEquals:
                token.actions.githubusercontent.com:aud: sts.amazonaws.com
                token.actions.githubusercontent.com:sub: !Sub repo:${GitHubOwner}@${GitHubOwnerId}/${GitHubRepo}@${GitHubRepoId}:environment:dev
      Policies:
        - PolicyName: request-deploy
          PolicyDocument:
            Version: '2012-10-17'
            Statement:
              - Sid: ChangeThisStackOnly
                Effect: Allow
                Action:
                  - cloudformation:CreateChangeSet
                  - cloudformation:DescribeChangeSet
                  - cloudformation:ExecuteChangeSet
                  - cloudformation:DeleteChangeSet
                  - cloudformation:DescribeStacks
                  - cloudformation:DescribeStackEvents
                  - cloudformation:ListStackResources
                  - cloudformation:GetTemplate
                Resource: !Sub arn:${AWS::Partition}:cloudformation:${AWS::Region}:${AWS::AccountId}:stack/order-api/*
              - Sid: UseSamTransform
                Effect: Allow
                Action: cloudformation:CreateChangeSet
                Resource: !Sub arn:${AWS::Partition}:cloudformation:${AWS::Region}:aws:transform/Serverless-2016-10-31
              - Sid: ReadTemplateSummary
                Effect: Allow
                Action: cloudformation:GetTemplateSummary
                Resource: '*'
              - Sid: UploadArtifacts
                Effect: Allow
                Action: [s3:GetObject, s3:PutObject]
                Resource: !Sub ${ArtifactBucket.Arn}/order-api/*
              - Sid: FindArtifacts
                Effect: Allow
                Action: [s3:ListBucket, s3:GetBucketLocation]
                Resource: !GetAtt ArtifactBucket.Arn
              - Sid: HandOverToCloudFormation
                Effect: Allow
                Action: iam:PassRole
                Resource: !GetAtt CfnExecutionRole.Arn
                Condition:
                  StringEquals:
                    iam:PassedToService: cloudformation.amazonaws.com

  # CloudFormation が使うロール。名前が order-api- で始まるリソースだけを作成・変更できる
  CfnExecutionRole:
    Type: AWS::IAM::Role
    Properties:
      AssumeRolePolicyDocument:
        Version: '2012-10-17'
        Statement:
          - Effect: Allow
            Principal:
              Service: cloudformation.amazonaws.com
            Action: sts:AssumeRole
      Policies:
        - PolicyName: manage-order-api
          PolicyDocument:
            Version: '2012-10-17'
            Statement:
              - Sid: Transform
                Effect: Allow
                Action: cloudformation:CreateChangeSet
                Resource: !Sub arn:${AWS::Partition}:cloudformation:${AWS::Region}:aws:transform/Serverless-2016-10-31
              - Sid: ReadArtifacts
                Effect: Allow
                Action: s3:GetObject
                Resource: !Sub ${ArtifactBucket.Arn}/order-api/*
              - Sid: Functions
                Effect: Allow
                Action:
                  - lambda:CreateFunction
                  - lambda:DeleteFunction
                  - lambda:GetFunction
                  - lambda:GetFunctionConfiguration
                  - lambda:GetFunctionCodeSigningConfig
                  - lambda:GetFunctionRecursionConfig
                  - lambda:GetRuntimeManagementConfig
                  - lambda:UpdateFunctionCode
                  - lambda:UpdateFunctionConfiguration
                  - lambda:AddPermission
                  - lambda:RemovePermission
                  - lambda:GetPolicy
                  - lambda:ListTags
                  - lambda:TagResource
                  - lambda:UntagResource
                Resource: !Sub arn:${AWS::Partition}:lambda:${AWS::Region}:${AWS::AccountId}:function:order-api-*
              - Sid: SqsTrigger
                Effect: Allow
                Action:
                  - lambda:CreateEventSourceMapping
                  - lambda:GetEventSourceMapping
                  - lambda:UpdateEventSourceMapping
                  - lambda:DeleteEventSourceMapping
                  - lambda:ListEventSourceMappings
                Resource: '*'
              - Sid: TagSqsTrigger
                Effect: Allow
                Action: [lambda:ListTags, lambda:TagResource, lambda:UntagResource]
                Resource: !Sub arn:${AWS::Partition}:lambda:${AWS::Region}:${AWS::AccountId}:event-source-mapping:*
              - Sid: FunctionRoles
                Effect: Allow
                Action:
                  - iam:CreateRole
                  - iam:DeleteRole
                  - iam:GetRole
                  - iam:UpdateRole
                  - iam:UpdateAssumeRolePolicy
                  - iam:TagRole
                  - iam:UntagRole
                  - iam:GetRolePolicy
                  - iam:PutRolePolicy
                  - iam:DeleteRolePolicy
                  - iam:ListRolePolicies
                  - iam:ListAttachedRolePolicies
                Resource: !Sub arn:${AWS::Partition}:iam::${AWS::AccountId}:role/order-api-*
              - Sid: AttachOnlyLambdaPolicies
                Effect: Allow
                Action: [iam:AttachRolePolicy, iam:DetachRolePolicy]
                Resource: !Sub arn:${AWS::Partition}:iam::${AWS::AccountId}:role/order-api-*
                Condition:
                  ArnEquals:
                    iam:PolicyARN:
                      - !Sub arn:${AWS::Partition}:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole
                      - !Sub arn:${AWS::Partition}:iam::aws:policy/service-role/AWSLambdaSQSQueueExecutionRole
              - Sid: PassFunctionRoles
                Effect: Allow
                Action: iam:PassRole
                Resource: !Sub arn:${AWS::Partition}:iam::${AWS::AccountId}:role/order-api-*
                Condition:
                  StringEquals:
                    iam:PassedToService: lambda.amazonaws.com
              - Sid: HttpApi
                Effect: Allow
                Action:
                  - apigateway:GET
                  - apigateway:POST
                  - apigateway:PUT
                  - apigateway:PATCH
                  - apigateway:DELETE
                Resource:
                  - !Sub arn:${AWS::Partition}:apigateway:${AWS::Region}::/apis
                  - !Sub arn:${AWS::Partition}:apigateway:${AWS::Region}::/apis/*
                  - !Sub arn:${AWS::Partition}:apigateway:${AWS::Region}::/tags/*
              - Sid: Queues
                Effect: Allow
                Action:
                  - sqs:CreateQueue
                  - sqs:DeleteQueue
                  - sqs:GetQueueAttributes
                  - sqs:SetQueueAttributes
                  - sqs:GetQueueUrl
                  - sqs:ListQueueTags
                  - sqs:TagQueue
                  - sqs:UntagQueue
                Resource: !Sub arn:${AWS::Partition}:sqs:${AWS::Region}:${AWS::AccountId}:order-api-*
              - Sid: Tables
                Effect: Allow
                Action:
                  - dynamodb:CreateTable
                  - dynamodb:DeleteTable
                  - dynamodb:UpdateTable
                  - dynamodb:Describe*
                  - dynamodb:GetResourcePolicy
                  - dynamodb:ListTagsOfResource
                  - dynamodb:TagResource
                  - dynamodb:UntagResource
                Resource: !Sub arn:${AWS::Partition}:dynamodb:${AWS::Region}:${AWS::AccountId}:table/order-api-*
              - Sid: LogGroups
                Effect: Allow
                Action:
                  - logs:CreateLogGroup
                  - logs:DeleteLogGroup
                  - logs:PutRetentionPolicy
                  - logs:DeleteRetentionPolicy
                  - logs:GetDataProtectionPolicy
                  - logs:ListTagsForResource
                  - logs:TagResource
                  - logs:UntagResource
                Resource: !Sub arn:${AWS::Partition}:logs:${AWS::Region}:${AWS::AccountId}:log-group:order-api-*
              - Sid: FindLogGroups
                Effect: Allow
                Action: [logs:DescribeLogGroups, logs:DescribeIndexPolicies]
                Resource: '*'
              - Sid: Alarms
                Effect: Allow
                Action:
                  - cloudwatch:PutMetricAlarm
                  - cloudwatch:DeleteAlarms
                  - cloudwatch:DescribeAlarms
                  - cloudwatch:ListTagsForResource
                  - cloudwatch:TagResource
                  - cloudwatch:UntagResource
                Resource: !Sub arn:${AWS::Partition}:cloudwatch:${AWS::Region}:${AWS::AccountId}:alarm:order-api-*

Outputs:
  DeployRoleArn:
    Description: GitHub の Secret AWS_DEPLOY_ROLE_ARN に登録する
    Value: !GetAtt DeployRole.Arn
  CfnExecutionRoleArn:
    Description: GitHub の Secret AWS_CFN_ROLE_ARN に登録する
    Value: !GetAtt CfnExecutionRole.Arn
  ArtifactBucketName:
    Description: GitHub の Secret ARTIFACT_BUCKET に登録する
    Value: !Ref ArtifactBucket
```

手順（2 と 3 は **確認を取ってから** 実行する）：

1. GitHub の ID を調べる。

   ```bash
   gh api repos/<owner>/order-api --jq '{owner_id: .owner.id, repo_id: .id}'
   ```

2. ポリシーを IAM Access Analyzer で検証する。`cfn-policy-validator`（AWS 公式のツール）を使うか、値を埋めたポリシーを `aws accessanalyzer validate-policy` に渡す。`ERROR` と `SECURITY_WARNING` が出たら、直して再検証する。結果を報告し、作者がポリシーの内容を見てから次へ進む。

3. 土台のスタックを作る。

   ```bash
   aws cloudformation deploy \
     --stack-name github-deploy-order-api \
     --template-file infra/github-oidc.yaml \
     --capabilities CAPABILITY_IAM \
     --parameter-overrides GitHubOwner=<owner> GitHubOwnerId=<owner_id> GitHubRepoId=<repo_id>
   ```

   **スタック名を `order-api-` で始めないこと。** 始めると、CfnExecutionRole が自分自身の権限を書き換えられるようになる。

   GitHub の OIDC プロバイダーが AWS アカウントに既にある場合は、`CreateOidcProvider=false` を足す。

**信頼ポリシーの `sub` に数字の ID が入っている理由**：2026年7月15日より後に作ったリポジトリでは、GitHub が発行するトークンの `sub` が `repo:所有者@所有者ID/リポジトリ@リポジトリID:...` の形になる。ネット上の記事に多い `repo:所有者/リポジトリ:...` の形では認証に失敗する。
参考：https://docs.github.com/en/actions/reference/security/oidc

### 5.2 GitHub 側の設定

1. Settings → Environments で `dev` を作る。
   - Required reviewers に自分を指定する（デプロイ前に承認を求める）
   - Deployment branches を `main` だけにする
2. `dev` の Environment secrets に、土台のスタックの Outputs を登録する。

   | Secret 名 | 値 |
   |---|---|
   | `AWS_DEPLOY_ROLE_ARN` | `DeployRoleArn` |
   | `AWS_CFN_ROLE_ARN` | `CfnExecutionRoleArn` |
   | `ARTIFACT_BUCKET` | `ArtifactBucketName` |

### 5.3 デプロイ：`.github/workflows/deploy.yml`

```yaml
name: Deploy

on:
  workflow_dispatch:      # 手動で実行したときだけデプロイする

permissions:
  contents: read

concurrency:
  group: deploy-dev
  cancel-in-progress: false  # デプロイの途中では止めない

jobs:
  ci:
    uses: ./.github/workflows/ci.yml

  deploy:
    needs: ci             # テストに通らなければデプロイしない
    if: github.ref == 'refs/heads/main'
    runs-on: ubuntu-latest
    timeout-minutes: 20
    environment: dev
    permissions:
      contents: read
      id-token: write     # OIDC のトークンを受け取るために必要
    steps:
      - uses: actions/checkout@v7
      - uses: actions/setup-java@v6
        with:
          distribution: temurin
          java-version: '25'
          cache: maven
          cache-dependency-path: app/pom.xml
      - uses: aws-actions/setup-sam@v3

      - name: ビルド
        run: sam build
        env:
          MAVEN_ARGS: -DskipTests   # テストは ci ジョブで実行済み

      # ビルドが終わってから認証する（ビルド中のライブラリに AWS の権限を渡さない）
      - uses: aws-actions/configure-aws-credentials@v6
        with:
          role-to-assume: ${{ secrets.AWS_DEPLOY_ROLE_ARN }}
          aws-region: ap-northeast-1
          mask-aws-account-id: true

      # 公開リポジトリのログは誰でも読める。成功時の出力には API の URL が含まれるので表示しない
      - name: デプロイ
        env:
          CFN_ROLE_ARN: ${{ secrets.AWS_CFN_ROLE_ARN }}
          ARTIFACT_BUCKET: ${{ secrets.ARTIFACT_BUCKET }}
        run: |
          if sam deploy \
              --stack-name order-api \
              --s3-bucket "$ARTIFACT_BUCKET" \
              --s3-prefix order-api \
              --role-arn "$CFN_ROLE_ARN" \
              --capabilities CAPABILITY_IAM \
              --no-confirm-changeset \
              --no-fail-on-empty-changeset > "$RUNNER_TEMP/deploy.log" 2>&1; then
            echo "デプロイに成功しました"
          else
            cat "$RUNNER_TEMP/deploy.log"
            exit 1
          fi
```

**完了条件**：

1. Actions の画面から Deploy を実行し、承認後に成功する。
2. `scripts/verify.sh` がもう一度すべて通る。
3. Actions のログに、API の URL と AWS アカウント ID が出ていない。
4. main 以外のブランチから Deploy を実行しても、デプロイされない。

## 6. 公開リポジトリでの注意

- **API の URL を公開しない。** フェーズ 4 で認証を付けるまで、誰でも注文できる状態になる。README、Issue、Pull Request、Actions のログに書かない。
- **CfnExecutionRole は強い権限を持つ。** `order-api-` で始まるロールには、どんな権限でも付けられる。main の保護、承認、ブランチの制限は、この権限を守るためのものなので外さない。さらに絞る場合は、発展として Permissions Boundary を使う。
- **`pull_request_target` は使わない。** 他人の Pull Request のコードが、Secrets のある環境で動くおそれがある。

## 7. CLAUDE.md に足す内容

```markdown
## Git と CI/CD
- CI/CD の仕様は docs/order-api-cicd.md にある
- main に直接 push しない。feature ブランチから Pull Request を出す
- 次の操作は実行前に確認を取る: リポジトリの作成、AWS の土台の作成、Deploy の実行
- API の URL、AWS アカウント ID、ARN を、コミット・README・Pull Request に書かない
- samconfig.toml をコミットしない
```

## 8. README に書くこと

- CI のバッジと構成図
- 何を守る設計か（待たせない、二重に処理しない、失敗を失わない）
- 「同じ注文を2回処理しても在庫は1回分しか減らない」ことを確かめるテスト（T2、T3、T7）へのリンク
- 選ばなかった方法とその理由（例：先に存在を確認してから書く方式を使わない理由）
- アクセスキーを使わないデプロイ（OIDC）の説明

## 9. うまくいかないとき

| 症状 | 確認すること |
|---|---|
| `Not authorized to perform sts:AssumeRoleWithWebIdentity` | 信頼ポリシーの `sub` の ID、`environment: dev` の名前、`id-token: write` |
| `is not authorized to perform: ...` でデプロイが失敗 | CfnExecutionRole に足りない操作。エラーに出た操作だけを足し、`*` に広げない |
| `sam build` が遅い、失敗する | `sam build` は Maven のテストも動かす。CD では `MAVEN_ARGS: -DskipTests` を付けている |
| CI の T1〜T7 だけ失敗 | Testcontainers が `amazon/dynamodb-local` を取得できているか |

## 10. 片付け

`sam delete --stack-name order-api` で API を消す。土台のスタック `github-deploy-order-api` は残しておけば、Deploy を実行するだけで作り直せる。土台も消す場合は、先に S3 バケットの中身を空にする。
