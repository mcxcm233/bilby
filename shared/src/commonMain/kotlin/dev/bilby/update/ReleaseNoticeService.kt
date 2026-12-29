package dev.bilby.update

import dev.bilby.AppBuild
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

/** Reports new upstream versions in the fork's startup prompt and About page. */
class ReleaseNoticeService(checksOnStartup: Boolean = !AppBuild.debug) : GithubUpdateService<AvailableUpdate>(
    releases = GithubReleaseClient(HttpClient(OkHttp), userAgent = "Bilby/${AppBuild.versionName}"),
    currentVersion = AppBuild.versionName,
    checksOnStartup = checksOnStartup,
) {
    override suspend fun resolve(release: LatestRelease): AvailableUpdate = object : AvailableUpdate {
        override val version = release.version
        override val notes = release.notes
        override val pageUrl = release.pageUrl
        override val downloadSize = 0L
        override val canInstallInApp = false
    }

    override suspend fun downloadAndInstall(update: AvailableUpdate) = Unit
}
