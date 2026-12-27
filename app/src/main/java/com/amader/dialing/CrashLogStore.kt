package com.amader.dialing

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

internal object CrashLogStore {
    private const val NAME="last-crash.txt"
    fun install(context:Context){
        val file=File(context.filesDir,NAME)
        val previous=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler{thread,error->
            try{file.writeText("Thread: ${thread.name}\nTime: ${System.currentTimeMillis()}\n${error.stackTraceToString()}")}catch(_:Exception){}
            previous?.uncaughtException(thread,error)
        }
    }
    fun read(context:Context):String{val file=File(context.filesDir,NAME);return if(file.exists())file.readText() else "No crash recorded."}
    fun share(context:Context){
        try{
            val file=File(context.filesDir,NAME)
            if(!file.exists())file.writeText(read(context))
            val uri=FileProvider.getUriForFile(context,"${context.packageName}.fileprovider",file)
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply{type="text/plain";putExtra(Intent.EXTRA_STREAM,uri);addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)},"Share crash log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }catch(_:Exception){}
    }
}
