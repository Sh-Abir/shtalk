package com.amader.dialing

object DialerFormatters {
    fun dayKey(timestamp:Long):String = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.getDefault()).format(java.util.Date(timestamp))
    fun groupKey(timestamp:Long, number:String):String = dayKey(timestamp)+"|"+number.filter(Char::isDigit)
    fun formatDuration(seconds:Int):String = "%02d:%02d".format(java.util.Locale.US, seconds.coerceAtLeast(0)/60, seconds.coerceAtLeast(0)%60)
}
