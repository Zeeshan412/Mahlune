package io.mahlune.ui

import io.mahlune.remoteconfig.RemoteConfigData

private const val PROJECT = "https://github.com/Zeeshan412/Mahlune"

/** The app's links: the remote config's value when it sends one, else the built-in one. */
internal class AppLinks(config: RemoteConfigData?) {
    val website: String = config?.features?.websiteUrl ?: PROJECT

    /** Null where the app has no such channel or address: nothing is shown for it. */
    val telegram: String? = config?.features?.telegramUrl
    val feedbackEmail: String? = config?.features?.feedbackEmail
    val feedbackIssue: String = config?.features?.feedbackIssueUrl ?: "$PROJECT/issues/new"
    val sourceCode: String = config?.features?.sourceCodeUrl ?: PROJECT
    val terms: String = config?.features?.termsUrl ?: "$PROJECT/blob/main/TERMS.md"
    val changelog: String = config?.features?.changelogUrl ?: "$PROJECT/releases"
}
