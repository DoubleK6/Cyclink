package com.cyclink.app

import android.app.Application
import com.cyclink.app.group.GroupManager
import timber.log.Timber

class CyclinkApp : Application() {

    lateinit var groupManager: GroupManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        if (com.cyclink.app.BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        groupManager = GroupManager(this)
    }

    companion object {
        lateinit var instance: CyclinkApp
            private set
    }
}