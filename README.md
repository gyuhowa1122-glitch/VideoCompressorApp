# VideoCompressorApp

Jetpack Media3 Transformerを使うローカル動画圧縮Androidアプリ。トリミング、複数一括圧縮、履歴、ダークモード対応。

## ライセンス

MIT License。詳細は [LICENSE](LICENSE) を参照してください。

---

# 動画圧縮アプリ (VideoCompressorApp)

Jetpack Media3 Transformer を使用したローカル動画圧縮 Android アプリです。
Kotlin / Android Studio 用プロジェクト一式です。

## 開くには
1. Android Studio を起動し `File > Open` でこの `VideoCompressorApp` フォルダを選択してください。
2. 初回同期時に Gradle Wrapper の実体 (`gradle/wrapper/gradle-wrapper.jar`) が
   このパッケージには含まれていません（バイナリファイルのため）。
   Android Studio が「Gradle wrapper が見つかりません」と表示した場合は、
   案内に従い **「Android Studio に同梱された Gradle を使用する」** を選択すれば自動的に解決されます。
   手元に Gradle がインストール済みであれば、プロジェクトルートで以下を1回実行しても解決できます。
   ```
   gradle wrapper --gradle-version 9.5.1
   ```
3. **Gradle JDK について**: 本プロジェクトは Gradle 9.5.1 / AGP 8.13.0 / Kotlin 2.3.0 を使用しており、
   いずれも **JDK 25 に正式対応**しています。`File > Settings > Build, Execution, Deployment > Build Tools > Gradle`
   の「Gradle JDK」欄は、手元の JDK 25（または Android Studio 同梱の Embedded JDK）をそのまま選択して問題ありません。
   以前のバージョン(Gradle 8.7 系)で発生していた `Unsupported class file major version 69` /
   `Incompatible Gradle JVM version` エラーは、この更新で解消されています。
4. Gradle Sync が完了したら、実機（Android 14/15, Dimensity 7025-Ultra 相当の端末を推奨）を接続して実行してください。

## 主な仕様
- 言語: Kotlin 2.3.0
- ビルドツール: Gradle 9.5.1 / Android Gradle Plugin 8.13.0（いずれも JDK 25 対応版）
- minSdk 26 / targetSdk 35 / compileSdk 35
- コアライブラリ: `androidx.media3:media3-transformer` ほか Media3 一式 (1.4.1)
- 動画選択: `ActivityResultContracts.GetContent("video/*")`（Android 13+ の Photo Picker に対応）
- 2GB超の動画はエラーメッセージ表示のみで処理を行いません
- 解像度: 元のまま / 1080p / 720p / 480p（`Presentation` エフェクトでスケーリング）
- 画質: 高画質(8Mbps) / 中画質(4Mbps) / 低画質(1.5Mbps)（`VideoEncoderSettings` でビットレート指定）
- 圧縮完了後、`MediaStore` 経由で共有ストレージ (`Movies/CompressedVideos/`) に保存
- `FileProvider` を用いて安全に `content://` URI を生成し、`Intent.ACTION_SEND` で
  LINE / Instagram 等へ直接共有可能

## ファイル構成
```
VideoCompressorApp/
├── build.gradle.kts                       (プロジェクトルート)
├── settings.gradle.kts
├── gradle.properties
├── gradle/wrapper/gradle-wrapper.properties
├── app/
│   ├── build.gradle.kts                   (Media3依存関係含む)
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml            (パーミッション & FileProvider設定)
│       ├── java/com/example/videocompressor/
│       │   └── MainActivity.kt            (全ロジック)
│       └── res/
│           ├── layout/activity_main.xml   (全UIコンポーネント)
│           ├── values/{strings,colors,themes}.xml
│           ├── xml/file_paths.xml         (FileProvider用パス設定)
│           ├── drawable/ic_launcher_*.xml
│           └── mipmap-anydpi-v26/ic_launcher*.xml
```

## 新機能（今回の追加分）
- **動画トリミング**: 動画を1本だけ選んだ場合、圧縮前に開始・終了位置をスライダーで指定できます（2秒未満の動画では非表示）。
- **複数動画の一括圧縮**: 「動画を選択」で複数本選ぶと自動的に一括圧縮モードになり、同じ解像度/画質設定で順番に圧縮 → 都度共有ストレージへ自動保存します（トリミングは単体モードのみ）。各動画の進捗・完了後は個別に共有できます。
- **圧縮履歴**: 画面右上の「履歴」から、過去に保存した圧縮結果の一覧（サイズ削減率・設定・日時）を確認し、再共有や履歴からの削除ができます。履歴はアプリ内部ストレージの `history.json` に保存され、実ファイルは削除されません。
- **ダークモード対応**: 端末のライト/ダーク設定に追随します（`values-night/` にダーク用の配色を追加）。

## 注意事項
- `applicationId` は `com.example.videocompressor` にしてあります。必要に応じて変更してください。
- Kotlin 2.x では `android { kotlinOptions { } }` が非推奨になったため、`kotlin { compilerOptions { jvmTarget.set(...) } }`
  の新DSLで記述しています（`app/build.gradle.kts` 参照）。
- Media3 のバージョン (`1.4.1`) は `app/build.gradle.kts` の `media3Version` 変数で一括変更できます。
  最新の安定版に上げたい場合はここを書き換えて Gradle Sync してください。
- 実機によってはハードウェアエンコーダの制約で指定ビットレート通りにならない場合があります
  (`DefaultEncoderFactory` に `setEnableFallback(true)` を設定し、端末非対応設定時は自動でフォールバックします)。
