import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Capibara Traductor"
    versionCode = 15
    contentWarning = ContentWarning.MIXED
    source {
        lang = "es"
        baseUrl = "https://capibaratraductor.com"
    }
}
