package com.amader.dialing

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Small local index for call/recording metadata.  The provider and audio
 * files remain the source of truth; this index makes detail screens instant
 * and survives process restarts without relying on SharedPreferences scans. */
class CallMetadataDbHelper(context: Context) : SQLiteOpenHelper(context, "shtalk_metadata.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE call_history (id INTEGER PRIMARY KEY AUTOINCREMENT, number TEXT NOT NULL, name TEXT, source TEXT NOT NULL, direction TEXT NOT NULL, timestamp INTEGER NOT NULL, duration INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'completed')")
        db.execSQL("CREATE TABLE recording_metadata (id INTEGER PRIMARY KEY AUTOINCREMENT, call_id INTEGER, number TEXT NOT NULL, path TEXT, uri TEXT, duration INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, mime TEXT NOT NULL DEFAULT 'audio/wav')")
        db.execSQL("CREATE INDEX idx_call_number_time ON call_history(number,timestamp DESC)")
        db.execSQL("CREATE INDEX idx_recording_number_time ON recording_metadata(number,created_at DESC)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) { if (oldVersion < 1) onCreate(db) }
    fun insertCall(number:String, name:String?, source:String, direction:String, timestamp:Long, duration:Int, status:String="completed"):Long {
        val v=ContentValues().apply { put("number",number); put("name",name); put("source",source); put("direction",direction); put("timestamp",timestamp); put("duration",duration); put("status",status) }
        return writableDatabase.insert("call_history",null,v)
    }
    fun insertRecording(callId:Long?, number:String, path:String?, uri:String?, duration:Int, createdAt:Long=System.currentTimeMillis(), mime:String="audio/wav"):Long {
        val v=ContentValues().apply { if(callId!=null) put("call_id",callId); put("number",number); put("path",path); put("uri",uri); put("duration",duration); put("created_at",createdAt); put("mime",mime) }
        return writableDatabase.insert("recording_metadata",null,v)
    }
    override fun close() { super.close() }
}
