package com.putair.putair

import android.app.Application
import com.putair.putair.data.AppDatabase
import com.putair.putair.data.UploadRepository
import com.putair.putair.inspector.UploadInspectorAndFixer
import com.putair.putair.tor.OrbotProxyManager
import com.putair.putair.upload.UploadEngine

class PutInAirApp : Application() {

    lateinit var database: AppDatabase
        private set

    lateinit var uploadRepository: UploadRepository
        private set

    lateinit var orbotProxyManager: OrbotProxyManager
        private set

    lateinit var uploadInspectorAndFixer: UploadInspectorAndFixer
        private set

    lateinit var uploadEngine: UploadEngine
        private set

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(this)
        uploadRepository = UploadRepository(database.uploadDao())
        orbotProxyManager = OrbotProxyManager(this)
        uploadInspectorAndFixer = UploadInspectorAndFixer(
            repository = uploadRepository,
            orbotProxyManager = orbotProxyManager
        )
        uploadEngine = UploadEngine(
            context = this,
            repository = uploadRepository,
            orbotProxyManager = orbotProxyManager,
            inspector = uploadInspectorAndFixer
        )
    }
}
