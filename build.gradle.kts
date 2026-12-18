plugins {
    id("com.android.application") version "8.2.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.22" apply false
}

// Surface the real failure reason as a GitHub Actions annotation, since the
// step log itself needs sign-in to read.
gradle.buildFinished(object : org.gradle.api.Action<org.gradle.BuildResult> {
    override fun execute(result: org.gradle.BuildResult) {
        var failure: Throwable? = result.failure
        while (failure != null) {
            println("::error::BUILD FAILURE: " +
                failure.toString().replace("\n", " | "))
            failure = failure.cause
        }
    }
})
