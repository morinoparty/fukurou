// Maven Central は CI のランナーの IP を数分単位で 429 で拒否することがあるため、Google のミラーを先に見る。
// ミラーに無いものだけ、後ろのリポジトリから取る（プラグインポータルも中身の多くを Maven Central に転送する）
pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
    }
}

// 依存は基本的に Maven Central。エージェントのサブプロジェクト（kotlin/agent、kotlin/e2e-companion）が
// compileOnly で使う Paper の API だけは repo.papermc.io から取る（content のフィルタで、そのグループ以外は探しに行かない）。
// どちらも公開する成果物の依存には現れないので、JitPack の利用側は Maven Central だけで解決できる
dependencyResolutionManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        maven("https://repo.papermc.io/repository/maven-public/") {
            name = "papermc"
            content {
                includeGroup("io.papermc.paper")
                // paper-api 1.20.4 の推移的な依存（bungeecord-chat の deprecated ビルド）は papermc にしか無い
                includeGroup("net.md-5")
            }
        }
        // papermc より前に置くと、papermc にしか無いものを Maven Central にも問い合わせて 429 で失敗する
        mavenCentral()
    }
}
rootProject.name = "fukurou"

// サーバー内エージェント（v3 設計 §1）。どれも公開しない。agent と agent-api の成果物はコアの jar に入れる
include("agent-api", "agent", "e2e-companion")
