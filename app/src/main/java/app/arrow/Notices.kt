package app.arrow

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.*
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** Each kind can be turned off by itself in Android's settings, so Arrow has no switches of its own. */
enum class Notice(val title: String, val about: String, val importance: Int) {
    UPDATE("New versions", "When a newer Arrow is ready", NotificationManager.IMPORTANCE_DEFAULT),
    COMPUTER("Computers on and off", "When a computer stops answering or comes back", NotificationManager.IMPORTANCE_DEFAULT),
    FILES("Files", "When an upload or download has ended", NotificationManager.IMPORTANCE_DEFAULT),
    COMMAND("Commands", "When a command has ended", NotificationManager.IMPORTANCE_DEFAULT),
    WORKING("Still working", "While Arrow finishes something in the background", NotificationManager.IMPORTANCE_LOW),
}

object Notices {
    /** Whoever looks at Arrow sees it there already. */
    @Volatile var visible = false
    private const val JOB = 1; const val WORKING_ID = 1
    fun memory(context: Context) = context.getSharedPreferences("notices", Context.MODE_PRIVATE)

    fun prepare(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(Notice.entries.map { NotificationChannel(it.name, it.title, it.importance).apply { description = it.about } })
        val jobs = context.getSystemService(JobScheduler::class.java)
        // Fifteen minutes is the shortest Android allows.
        if (jobs.getPendingJob(JOB) == null) jobs.schedule(JobInfo.Builder(JOB, ComponentName(context, Lookout::class.java))
            .setPeriodic(15 * 60_000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build())
    }
    fun build(context: Context, kind: Notice, title: String, text: String?): Notification = Notification.Builder(context, kind.name)
        .setSmallIcon(R.drawable.icon_note).setContentTitle(title).setContentText(text).setStyle(text?.let { Notification.BigTextStyle().bigText(it) }).setAutoCancel(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE) // Names of files and commands stay off the lock screen when the owner hides them.
        .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
    /** A newer notice with the same [about] takes the place of the older one. */
    fun show(context: Context, kind: Notice, about: String, title: String, text: String? = null) {
        if (visible || (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) return
        context.getSystemService(NotificationManager::class.java).notify(kind.name + about, 2, build(context, kind, title, text))
    }

    private var working = 0
    /** Android soon freezes an app nobody looks at. While [block] runs, it doesn't. */
    suspend fun <T> working(context: Context, block: suspend () -> T): T {
        val service = Intent(context, Working::class.java)
        // Only an app in sight may start this. Otherwise the work goes on for as long as Android lets it.
        synchronized(this) { if (working++ == 0) runCatching { context.startForegroundService(service) } }
        try { return block() } finally { synchronized(this) { if (--working == 0) runCatching { context.startService(service.setAction("stop")) } } }
    }
}

/** Does nothing itself. It only tells Android that Arrow is busy. */
class Working : Service() {
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        // Also before stopping: Android insists on it once the service was asked for.
        startForeground(Notices.WORKING_ID, Notices.build(this, Notice.WORKING, "Arrow is still working", null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (intent?.action == "stop") stopSelf()
        return START_NOT_STICKY
    }
    override fun onTimeout(id: Int, type: Int) = stopSelf()
}

/** What changed since the last look. A computer that is new here has nothing to compare with. */
fun turned(before: Map<String, Boolean>, now: Map<String, Boolean>) = now.filter { (id, on) -> before[id] != null && before[id] != on }

/** Looks every now and then whether the computers answer, and once a day for a newer Arrow. It never logs in: that takes the owner. */
class Lookout : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onStartJob(job: JobParameters): Boolean {
        scope.launch { try { look() } catch (e: CancellationException) { throw e } catch (_: Exception) {} finally { jobFinished(job, false) } }
        return true
    }
    override fun onStopJob(job: JobParameters): Boolean { scope.coroutineContext.cancelChildren(); return false }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private suspend fun look() {
        val memory = Notices.memory(this); val now = System.currentTimeMillis()
        if (now - memory.getLong("asked", 0) > 20 * 3_600_000L) {
            try { Updates.find(this)?.let { if (memory.getString("told", null) != it.version) { Notices.show(this, Notice.UPDATE, "", "Arrow ${it.version} is ready", "Open Arrow to install it."); memory.edit().putString("told", it.version).apply() } }
                memory.edit().putLong("asked", now).apply() } catch (_: IOException) {} // Next time, then.
        }
        // Without Tailscale every computer seems to be off, and that would be wrong.
        val network = getSystemService(ConnectivityManager::class.java)
        if (network.getNetworkCapabilities(network.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return
        val computers = Store(noBackupFilesDir).load().computers
        val before = computers.filter { memory.contains("on-" + it.id) }.associate { it.id to memory.getBoolean("on-" + it.id, false) }
        val answers = coroutineScope { computers.map { c -> async { c.id to (answers(c) || (before[c.id] == true && run { delay(20_000); answers(c) })) } }.awaitAll().toMap() }
        val changed = turned(before, answers)
        for (c in computers) changed[c.id]?.let { on -> Notices.show(this, Notice.COMPUTER, c.id, if (on) "${c.name} is back" else "${c.name} stopped answering", if (on) null else "It may be off, asleep or offline.") }
        memory.edit().apply { answers.forEach { (id, on) -> putBoolean("on-$id", on) } }.apply()
    }
    private fun answers(c: Computer) = try { Socket().use { it.connect(InetSocketAddress(c.address, c.port), 6_000) }; true } catch (_: IOException) { false }
}
