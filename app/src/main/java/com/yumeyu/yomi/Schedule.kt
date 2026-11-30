package com.yumeyu.yomi

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.UUID

/**
 * 定時に台本を作り、そのままエピソードにする予約。
 *
 * @property days 曜日（[Calendar.SUNDAY]〜[Calendar.SATURDAY]）。空なら毎日
 * @property voice 一人語りの声。[voiceA]・[voiceB] は掛け合いの声
 */
data class ScriptSchedule(
    val id: String = UUID.randomUUID().toString(),
    val enabled: Boolean = true,
    val hour: Int = 6,
    val minute: Int = 30,
    val days: Set<Int> = emptySet(),
    val mode: Script.Mode = Script.Mode.Dialogue,
    val material: String = "",
    val voice: String = Settings.DEFAULT_VOICE,
    val voiceA: String = Settings.PRESET_VOICES[0],
    val voiceB: String = Settings.PRESET_VOICES[1],
) {
    val timeLabel: String get() = "%d:%02d".format(hour, minute)

    val daysLabel: String
        get() = when {
            days.isEmpty() || days.size == 7 -> "毎日"
            days == WEEKDAYS -> "平日"
            days == WEEKEND -> "週末"
            else -> DAY_ORDER.filter { it in days }.joinToString("・") { DAY_NAMES.getValue(it) }
        }

    val voicesLabel: String
        get() = if (mode == Script.Mode.Dialogue) "$voiceA・$voiceB" else voice

    /** [from] より後で、いちばん近い実行時刻 */
    fun nextTriggerAt(from: Long = System.currentTimeMillis()): Long {
        val c = Calendar.getInstance().apply {
            timeInMillis = from
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        repeat(8) {
            if (c.timeInMillis > from && (days.isEmpty() || c.get(Calendar.DAY_OF_WEEK) in days)) {
                return c.timeInMillis
            }
            c.add(Calendar.DAY_OF_MONTH, 1)
        }
        return c.timeInMillis
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("enabled", enabled).put("hour", hour).put("minute", minute)
        .put("days", JSONArray(days.sorted())).put("mode", mode.name).put("material", material)
        .put("voice", voice).put("voiceA", voiceA).put("voiceB", voiceB)

    companion object {
        /** 画面に並べる順（日曜はじまり） */
        val DAY_ORDER = listOf(
            Calendar.SUNDAY, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
            Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY,
        )
        val DAY_NAMES = mapOf(
            Calendar.SUNDAY to "日", Calendar.MONDAY to "月", Calendar.TUESDAY to "火",
            Calendar.WEDNESDAY to "水", Calendar.THURSDAY to "木", Calendar.FRIDAY to "金",
            Calendar.SATURDAY to "土",
        )
        private val WEEKDAYS = setOf(
            Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY,
        )
        private val WEEKEND = setOf(Calendar.SATURDAY, Calendar.SUNDAY)

        fun fromJson(o: JSONObject) = ScriptSchedule(
            id = o.getString("id"),
            enabled = o.optBoolean("enabled", true),
            hour = o.getInt("hour"),
            minute = o.getInt("minute"),
            days = o.optJSONArray("days")?.let { a -> List(a.length()) { a.getInt(it) }.toSet() }.orEmpty(),
            mode = Script.Mode.valueOf(o.getString("mode")),
            material = o.optString("material"),
            voice = o.optString("voice", Settings.DEFAULT_VOICE),
            voiceA = o.optString("voiceA", Settings.PRESET_VOICES[0]),
            voiceB = o.optString("voiceB", Settings.PRESET_VOICES[1]),
        )
    }
}

/** 予約の保存と、アラームの登録 */
class ScheduleStore private constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("yomi_schedules", Context.MODE_PRIVATE)
    private val _schedules = MutableStateFlow(load())
    val schedules: StateFlow<List<ScriptSchedule>> = _schedules.asStateFlow()

    fun get(id: String): ScriptSchedule? = _schedules.value.firstOrNull { it.id == id }

    fun save(schedule: ScriptSchedule) = synchronized(this) {
        val list = _schedules.value
        write(if (list.any { it.id == schedule.id }) list.map { if (it.id == schedule.id) schedule else it } else list + schedule)
        arm(schedule)
    }

    fun delete(id: String) = synchronized(this) {
        get(id)?.let { disarm(it) }
        write(_schedules.value.filterNot { it.id == id })
    }

    /** すべての予約のアラームを登録し直す（起動時・端末の再起動後・アプリの更新後） */
    fun armAll() = _schedules.value.forEach { arm(it) }

    /** 有効なら次の実行時刻にアラームを入れ、無効なら外す */
    fun arm(schedule: ScriptSchedule) {
        if (!schedule.enabled) {
            disarm(schedule)
            return
        }
        val at = schedule.nextTriggerAt()
        // 正確なアラームで起こされた直後は、裏からでも前面サービスを始めてよい
        if (canUseExactAlarms(context)) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(schedule.id))
        } else {
            // 正確なアラームを許されていなければ、多少ずれるアラームで代わりにする（裏から始められないことがある）
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(schedule.id))
        }
        Log.i(TAG, "schedule ${schedule.id} armed at $at")
    }

    private fun disarm(schedule: ScriptSchedule) = alarms.cancel(pending(schedule.id))

    private val alarms get() = context.getSystemService(AlarmManager::class.java)

    private fun pending(id: String): PendingIntent = PendingIntent.getBroadcast(
        context, id.hashCode(),
        Intent(context, ScheduleReceiver::class.java).setAction(ACTION_FIRE).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun write(list: List<ScriptSchedule>) {
        prefs.edit().putString(KEY, JSONArray(list.map { it.toJson() }).toString()).apply()
        _schedules.value = list
    }

    private fun load(): List<ScriptSchedule> =
        prefs.getString(KEY, null)?.let { s ->
            runCatching {
                val a = JSONArray(s)
                List(a.length()) { ScriptSchedule.fromJson(a.getJSONObject(it)) }
            }.getOrNull()
        }.orEmpty()

    companion object {
        private const val TAG = "Yomi"
        private const val KEY = "schedules"
        const val ACTION_FIRE = "com.yumeyu.yomi.SCHEDULE_FIRE"
        const val EXTRA_ID = "schedule_id"

        @Volatile
        private var instance: ScheduleStore? = null

        fun get(context: Context): ScheduleStore =
            instance ?: synchronized(this) {
                instance ?: ScheduleStore(context.applicationContext).also { instance = it }
            }
    }
}

/** 予約の時刻が来たら台本の作成を始め、次の回のアラームを入れる。端末の再起動後などはアラームを入れ直す */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = ScheduleStore.get(context)
        when (intent.action) {
            ScheduleStore.ACTION_FIRE -> {
                val schedule = intent.getStringExtra(ScheduleStore.EXTRA_ID)?.let { store.get(it) } ?: return
                if (!schedule.enabled) return
                Log.i("Yomi", "schedule ${schedule.id} fired")
                ScriptService.startScheduled(context, schedule)
                store.arm(schedule)
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> store.armAll()
        }
    }
}

/** Android 12 以降で、正確なアラームを使えるか */
fun canUseExactAlarms(context: Context): Boolean =
    Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
