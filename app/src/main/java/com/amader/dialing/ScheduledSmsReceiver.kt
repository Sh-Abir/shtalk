package com.amader.dialing

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

internal object ScheduledSmsStore {
    private const val PREFS="scheduled_sms"
    fun schedule(c:Context,phone:String,text:String,at:Long,id:Long=System.currentTimeMillis()){
        val p=c.getSharedPreferences(PREFS,0);val a=JSONArray(p.getString("items","[]"))
        a.put(JSONObject().apply{put("id",id);put("phone",phone);put("text",text);put("at",at);put("attempts",0);put("status","scheduled")})
        p.edit().putString("items",a.toString()).apply();arm(c,id,at)
    }
    fun arm(c:Context,id:Long,at:Long){
        val pi=PendingIntent.getBroadcast(c,id.toInt(),Intent(c,ScheduledSmsReceiver::class.java).putExtra("id",id),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,pi)
    }
    fun reschedule(c:Context){val a=JSONArray(c.getSharedPreferences(PREFS,0).getString("items","[]"));for(i in 0 until a.length()){val o=a.getJSONObject(i);if(o.optString("status")=="scheduled")arm(c,o.getLong("id"),o.getLong("at"))}}
}

class ScheduledSmsReceiver:BroadcastReceiver(){
    override fun onReceive(c:Context,i:Intent){
        val id=i.getLongExtra("id",0L);val p=c.getSharedPreferences("scheduled_sms",0);val a=JSONArray(p.getString("items","[]"))
        for(n in 0 until a.length()){val o=a.getJSONObject(n);if(o.optLong("id")!=id||o.optString("status")!="scheduled")continue
            val r=SmsApi.send(c.getSharedPreferences("sip",0).getString("user","").orEmpty(),SipSecretStore.read(c),o.optString("phone"),o.optString("text"),mapOf("sms_api_key" to SipSecretStore.readSmsApiKey(c),"sms_secret" to SipSecretStore.readSmsSecret(c)))
            if(r.ok||r.ambiguous||o.optInt("attempts")>=2)o.put("status",if(r.ok)"sent" else "failed").put("error",r.message)
            else{o.put("attempts",o.optInt("attempts")+1);val t=System.currentTimeMillis()+300000;o.put("at",t);ScheduledSmsStore.arm(c,id,t)}
            p.edit().putString("items",a.toString()).apply();return
        }
    }
}
class ScheduledSmsBootReceiver:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){if(i.action==Intent.ACTION_BOOT_COMPLETED)ScheduledSmsStore.reschedule(c)}}
