version = 28

cloudstream {
    description = "Arabic movies, series, anime and dramas from FaselHD (faselhd.online)"
    authors = listOf("Mehdi Marsaman")

    language = "ar"

    status = 1

    tvTypes = listOf("TvSeries", "Movie", "Anime", "AsianDrama")

    iconUrl = "https://www.google.com/s2/favicons?domain=faselhd.cc&sz=%size%"
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.1")
}
