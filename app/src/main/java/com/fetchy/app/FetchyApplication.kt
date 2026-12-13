package com.fetchy.app

import android.app.Application
import android.content.Context
import java.io.File

class FetchyApplication : Application() {
    lateinit var repo: DownloadRepository
        private set
    lateinit var engine: DownloadEngine
        private set

    override fun onCreate() {
        super.onCreate()
        repo = DownloadRepository(File(filesDir, "downloads.json"))
        engine = DownloadEngine(this, repo)
    }
}

val Context.fetchy: FetchyApplication
    get() = applicationContext as FetchyApplication
