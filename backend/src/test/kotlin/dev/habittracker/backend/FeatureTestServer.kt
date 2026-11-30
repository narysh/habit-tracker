package dev.habittracker.backend

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.nio.file.Files
import java.nio.file.Path

/** Disposable synthetic-data server, loopback only; never reads the user's backend.env or database. */
fun main(){
    val port = System.getenv("FEATURE_TEST_PORT")?.toIntOrNull() ?: 18082
    require(port in 1..65535) { "FEATURE_TEST_PORT must be between 1 and 65535" }
    val pg=testPostgresBuilder().setPort(0).setServerConfig("listen_addresses","127.0.0.1").start()
    val files=Files.createTempDirectory("habit-feature-files")
    val baseline = Settings(publicUrl="http://127.0.0.1:$port",jdbcUrl=pg.getJdbcUrl("postgres","postgres"),dbUser="postgres",dbPassword="synthetic-test-only",clientSecret="feature-test-only-".repeat(3),files=files,port=port)
    val settings = if (System.getenv("FEATURE_TEST_PLUGIN") == "true") baseline.copy(
        publicUrl = "https://127.0.0.1:18443",
        clientId = "habit-tracker-chatgpt",
        redirects = setOf("https://chatgpt.com/connector_platform_oauth_redirect"),
        publicPlugin = true,
        openAiDomainChallenge = "synthetic-domain-challenge"
    ) else baseline
    val store=Store(settings.jdbcUrl,settings.dbUser,"")
    Files.writeString(Path.of(".local/feature-test-server.pid"),ProcessHandle.current().pid().toString())
    Runtime.getRuntime().addShutdownHook(Thread {store.close();pg.close()})
    embeddedServer(Netty,host="127.0.0.1",port=port){backendModule(settings,store,SocialLogin(store,emptyMap(),settings.socialStateEncryptionKey),LoginThrottle(maxAttemptsPerMinute=500))}.start(wait=true)
}
