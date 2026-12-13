package com.smartprint.app

import android.app.Application

class SmartPrintApp : Application() {
    lateinit var printPipelineManager: PrintPipelineManager
        private set

    override fun onCreate() {
        super.onCreate()
        printPipelineManager = PrintPipelineManager(this)
    }
}
