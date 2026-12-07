package ph.nursesph.voiceover

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.RecoverableSecurityException
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.IntentSender
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10

class MainActivity : Activity() {

    private var service: RecorderService? = null
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var timerText: TextView
    private lateinit var statusText: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var btnMain: ImageButton
    private lateinit var labelMain: TextView
    private lateinit var btnPause: ImageButton
    private lateinit var labelPause: TextView
    private lateinit var pauseGroup: View
    private lateinit var cancelGroup: View
    private lateinit var countText: TextView
    private lateinit var listView: ListView

    private lateinit var playerBar: View
    private lateinit var playerName: TextView
    private lateinit var playerTime: TextView
    private lateinit var playerSeek: SeekBar
    private lateinit var playerToggle: ImageButton

    private val adapter = RecordingAdapter()
    private var player: MediaPlayer? = null
    private var playingUri: Uri? = null
    private var userSeeking = false

    private var lastState: RecorderService.State? = null
    private var saveDialogOpen = false
    private var startAfterPermission = false
    private var afterConsent: (() -> Unit)? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as RecorderService.LocalBinder).service
            lastState = null
            refreshRecorderUi()
            offerPendingTake()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            refreshRecorderUi()
            refreshPlayerUi()
            handler.postDelayed(this, 100)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        timerText = findViewById(R.id.timerText)
        statusText = findViewById(R.id.statusText)
        levelBar = findViewById(R.id.levelBar)
        btnMain = findViewById(R.id.btnMain)
        labelMain = findViewById(R.id.labelMain)
        btnPause = findViewById(R.id.btnPause)
        labelPause = findViewById(R.id.labelPause)
        pauseGroup = findViewById(R.id.pauseGroup)
        cancelGroup = findViewById(R.id.cancelGroup)
        countText = findViewById(R.id.countText)
        listView = findViewById(R.id.listView)
        playerBar = findViewById(R.id.playerBar)
        playerName = findViewById(R.id.playerName)
        playerTime = findViewById(R.id.playerTime)
        playerSeek = findViewById(R.id.playerSeek)
        playerToggle = findViewById(R.id.playerToggle)

        findViewById<TextView>(R.id.folderText).text = getString(R.string.saved_in, RecordingStore.displayPath())

        listView.adapter = adapter
        listView.emptyView = findViewById(R.id.emptyText)

        btnMain.setOnClickListener { onMainButton() }
        btnPause.setOnClickListener {
            val s = service ?: return@setOnClickListener
            if (s.state == RecorderService.State.RECORDING) s.pause() else s.resume()
            refreshRecorderUi()
        }
        findViewById<View>(R.id.btnCancel).setOnClickListener { confirmCancelTake() }

        playerToggle.setOnClickListener { togglePlayPause() }
        findViewById<View>(R.id.playerClose).setOnClickListener { stopPlayback() }
        playerSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) playerTime.text = timeLabel(progress.toLong(), sb?.max?.toLong() ?: 0L)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { userSeeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                userSeeking = false
                player?.seekTo(sb?.progress ?: 0)
            }
        })

        requestNeededPermissions()
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, RecorderService::class.java), conn, BIND_AUTO_CREATE)
        handler.post(ticker)
        loadRecordings()
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        runCatching { unbindService(conn) }
        service = null
        if (player?.isPlaying == true) player?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        stopPlayback()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- permissions

    private fun requestNeededPermissions() {
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            wanted += Manifest.permission.READ_MEDIA_AUDIO
            wanted += Manifest.permission.POST_NOTIFICATIONS
        } else {
            wanted += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        loadRecordings()
        if (startAfterPermission) {
            startAfterPermission = false
            if (hasMic()) startRecording()
        }
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- recording

    private fun onMainButton() {
        val s = service ?: return
        if (s.state == RecorderService.State.IDLE) startRecording() else stopAndName()
    }

    private fun startRecording() {
        val s = service ?: return
        if (!hasMic()) {
            startAfterPermission = true
            if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) &&
                getSharedPreferences("state", MODE_PRIVATE).getBoolean("asked_mic", false)
            ) {
                toast("Please allow the Microphone for this app in Settings › Apps › NursesPH Voice Over › Permissions.")
            }
            getSharedPreferences("state", MODE_PRIVATE).edit().putBoolean("asked_mic", true).apply()
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_PERMS)
            return
        }
        stopPlayback()
        if (!s.start()) {
            toast("Could not start recording. Another app may be using the microphone.")
        }
        refreshRecorderUi()
    }

    private fun stopAndName() {
        val s = service ?: return
        val file = s.stop()
        refreshRecorderUi()
        if (file == null) {
            toast("That take was too short to save.")
            return
        }
        showSaveDialog(file)
    }

    private fun confirmCancelTake() {
        val s = service ?: return
        if (s.state == RecorderService.State.IDLE) return
        val wasRecording = s.state == RecorderService.State.RECORDING
        if (wasRecording) s.pause()
        AlertDialog.Builder(this)
            .setTitle("Cancel this take?")
            .setMessage("This recording will be thrown away and not saved.")
            .setPositiveButton("Throw away") { _, _ ->
                s.cancel()
                refreshRecorderUi()
            }
            .setNegativeButton("Keep recording") { _, _ ->
                if (wasRecording) s.resume()
                refreshRecorderUi()
            }
            .setCancelable(false)
            .show()
    }

    private fun offerPendingTake() {
        if (saveDialogOpen) return
        if (service?.state != RecorderService.State.IDLE) return
        val f = RecorderService.pendingTake(this) ?: return
        showSaveDialog(f)
    }

    private fun showSaveDialog(file: File) {
        if (saveDialogOpen) return
        saveDialogOpen = true
        val input = EditText(this).apply {
            setText(defaultName())
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSelectAllOnFocus(true)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(22), dp(4), dp(22), 0)
            addView(input)
        }
        val length = formatDuration(RecordingStore.fileDurationMs(file))
        val dialog = AlertDialog.Builder(this)
            .setTitle("Name your recording")
            .setMessage("Length: $length\nIt will be saved as one full file.")
            .setView(box)
            .setCancelable(false)
            .setPositiveButton("Save", null)
            .setNegativeButton("Discard", null)
            .create()
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = RecordingStore.cleanName(input.text.toString())
                if (name.isEmpty()) {
                    input.error = "Please type a name"
                    return@setOnClickListener
                }
                dialog.dismiss()
                saveTake(file, name)
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Discard this recording?")
                    .setMessage("It will be deleted and cannot be recovered.")
                    .setPositiveButton("Discard") { _, _ ->
                        file.delete()
                        RecorderService.clearPendingTake(this)
                        dialog.dismiss()
                    }
                    .setNegativeButton("Go back", null)
                    .show()
            }
        }
        dialog.setOnDismissListener { saveDialogOpen = false }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    private fun saveTake(file: File, name: String) {
        toast("Saving…")
        Thread {
            val result = runCatching { RecordingStore.save(this, file, name) }
            runOnUiThread {
                result.onSuccess {
                    file.delete()
                    RecorderService.clearPendingTake(this)
                    toast("Saved: $name")
                    loadRecordings()
                }.onFailure {
                    toast("Could not save: ${it.message}")
                    showSaveDialog(file)
                }
            }
        }.start()
    }

    private fun refreshRecorderUi() {
        val s = service
        val state = s?.state ?: RecorderService.State.IDLE
        val elapsed = s?.elapsedMs() ?: 0L
        timerText.text = formatTimer(elapsed)

        if (state == RecorderService.State.RECORDING) {
            val amp = s?.amplitude() ?: 0
            val level = if (amp <= 0) 0 else ((20 * log10(amp / 32767.0) + 50) / 50 * 100).toInt()
            levelBar.progress = level.coerceIn(0, 100)
        } else {
            levelBar.progress = 0
        }

        if (state == lastState) return
        lastState = state
        when (state) {
            RecorderService.State.IDLE -> {
                statusText.text = "Ready to record"
                statusText.setTextColor(getColor(R.color.muted))
                btnMain.setImageResource(R.drawable.ic_mic)
                btnMain.setBackgroundResource(R.drawable.bg_circle_amber)
                btnMain.imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.ink))
                btnMain.contentDescription = getString(R.string.record)
                labelMain.text = getString(R.string.record)
                pauseGroup.visibility = View.INVISIBLE
                cancelGroup.visibility = View.INVISIBLE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            RecorderService.State.RECORDING, RecorderService.State.PAUSED -> {
                val rec = state == RecorderService.State.RECORDING
                statusText.text = if (rec) "● Recording" else "Paused"
                statusText.setTextColor(getColor(if (rec) R.color.rec_red else R.color.muted))
                btnMain.setImageResource(R.drawable.ic_stop)
                btnMain.setBackgroundResource(R.drawable.bg_circle_red)
                btnMain.imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                btnMain.contentDescription = getString(R.string.stop_save)
                labelMain.text = getString(R.string.stop_save)
                pauseGroup.visibility = View.VISIBLE
                cancelGroup.visibility = View.VISIBLE
                btnPause.setImageResource(if (rec) R.drawable.ic_pause else R.drawable.ic_play)
                labelPause.text = getString(if (rec) R.string.pause else R.string.resume)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // ---------------------------------------------------------------- list

    private fun loadRecordings() {
        Thread {
            val items = runCatching { RecordingStore.list(this) }.getOrDefault(emptyList())
            runOnUiThread {
                adapter.items = items
                adapter.notifyDataSetChanged()
                countText.text = if (items.isEmpty()) getString(R.string.my_recordings)
                else "${getString(R.string.my_recordings)} (${items.size})"
                if (playingUri != null && items.none { it.uri == playingUri }) stopPlayback()
            }
        }.start()
    }

    private fun share(rec: Recording) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "audio/mp4"
            putExtra(Intent.EXTRA_STREAM, rec.uri)
            putExtra(Intent.EXTRA_SUBJECT, rec.name)
            putExtra(Intent.EXTRA_TITLE, rec.name)
            clipData = ClipData.newRawUri(rec.name, rec.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share \"${rec.name}\""))
    }

    private fun showRowMenu(anchor: View, rec: Recording) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "Rename")
            menu.add(0, 2, 1, "Share")
            menu.add(0, 3, 2, "Delete")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> renameDialog(rec)
                    2 -> share(rec)
                    3 -> confirmDelete(rec)
                }
                true
            }
        }.show()
    }

    private fun renameDialog(rec: Recording) {
        val input = EditText(this).apply {
            setText(rec.name)
            setSingleLine()
            setSelectAllOnFocus(true)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Rename recording")
            .setView(box)
            .setPositiveButton("Rename") { _, _ ->
                val newName = RecordingStore.cleanName(input.text.toString())
                if (newName.isNotEmpty() && newName != rec.name) {
                    withConsent(rec.uri, isDelete = false) {
                        RecordingStore.rename(this, rec.uri, newName)
                        loadRecordings()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener { input.requestFocus() }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    private fun confirmDelete(rec: Recording) {
        AlertDialog.Builder(this)
            .setTitle("Delete \"${rec.name}\"?")
            .setMessage("This removes the file from your phone.")
            .setPositiveButton("Delete") { _, _ ->
                if (playingUri == rec.uri) stopPlayback()
                withConsent(rec.uri, isDelete = true) {
                    RecordingStore.delete(this, rec.uri)
                    loadRecordings()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Files made by an earlier install of the app need the user's OK before
     * they can be renamed or deleted. Android shows its own confirmation.
     */
    private fun withConsent(uri: Uri, isDelete: Boolean, action: () -> Unit) {
        try {
            action()
        } catch (e: SecurityException) {
            val sender: IntentSender? = when {
                Build.VERSION.SDK_INT >= 30 && isDelete ->
                    MediaStore.createDeleteRequest(contentResolver, listOf(uri)).intentSender
                Build.VERSION.SDK_INT >= 30 ->
                    MediaStore.createWriteRequest(contentResolver, listOf(uri)).intentSender
                e is RecoverableSecurityException -> e.userAction.actionIntent.intentSender
                else -> null
            }
            if (sender == null) {
                toast("Android did not allow that change.")
                return
            }
            // On Android 11+ the system deletes the file itself once you approve.
            afterConsent = if (Build.VERSION.SDK_INT >= 30 && isDelete) ({ loadRecordings() }) else action
            startIntentSenderForResult(sender, REQ_CONSENT, null, 0, 0, 0)
        } catch (e: Exception) {
            toast("Something went wrong: ${e.message}")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CONSENT) {
            val next = afterConsent
            afterConsent = null
            if (resultCode == RESULT_OK && next != null) {
                runCatching { next() }.onFailure { toast("Something went wrong: ${it.message}") }
            }
            loadRecordings()
        }
    }

    // ---------------------------------------------------------------- playback

    private fun play(rec: Recording) {
        if (service?.state != null && service?.state != RecorderService.State.IDLE) {
            toast("Stop the recording first.")
            return
        }
        if (playingUri == rec.uri && player != null) {
            togglePlayPause()
            return
        }
        stopPlayback()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(this, rec.uri)
            mp.prepare()
        } catch (e: Exception) {
            mp.release()
            toast("Could not play this file.")
            return
        }
        mp.setOnCompletionListener {
            it.seekTo(0)
            refreshPlayerUi()
            adapter.notifyDataSetChanged()
        }
        mp.start()
        player = mp
        playingUri = rec.uri
        playerName.text = rec.name
        playerSeek.max = mp.duration
        playerBar.visibility = View.VISIBLE
        adapter.notifyDataSetChanged()
    }

    private fun togglePlayPause() {
        val mp = player ?: return
        if (mp.isPlaying) mp.pause() else mp.start()
        refreshPlayerUi()
        adapter.notifyDataSetChanged()
    }

    private fun stopPlayback() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        playingUri = null
        if (::playerBar.isInitialized) playerBar.visibility = View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun refreshPlayerUi() {
        val mp = player ?: return
        val playing = runCatching { mp.isPlaying }.getOrDefault(false)
        playerToggle.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        if (!userSeeking) {
            val pos = runCatching { mp.currentPosition }.getOrDefault(0)
            playerSeek.progress = pos
            playerTime.text = timeLabel(pos.toLong(), playerSeek.max.toLong())
        }
    }

    // ---------------------------------------------------------------- adapter

    private inner class RecordingAdapter : BaseAdapter() {
        var items: List<Recording> = emptyList()
        private val dateFmt = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.US)

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.row_recording, parent, false)
            val rec = items[position]
            val isCurrent = rec.uri == playingUri
            val isPlaying = isCurrent && runCatching { player?.isPlaying == true }.getOrDefault(false)

            v.findViewById<TextView>(R.id.rowName).text = rec.name
            v.findViewById<TextView>(R.id.rowMeta).text = listOf(
                formatDuration(rec.durationMs),
                formatSize(rec.sizeBytes),
                dateFmt.format(Date(rec.dateAddedSec * 1000))
            ).joinToString("  •  ")
            v.setBackgroundResource(if (isCurrent) R.drawable.bg_row_playing else R.drawable.bg_row)

            val playBtn = v.findViewById<ImageButton>(R.id.rowPlay)
            playBtn.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            playBtn.setOnClickListener { play(rec) }
            v.setOnClickListener { play(rec) }
            v.findViewById<View>(R.id.rowShare).setOnClickListener { share(rec) }
            v.findViewById<View>(R.id.rowMore).setOnClickListener { showRowMenu(it, rec) }
            return v
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun defaultName(): String =
        "Voice Over " + SimpleDateFormat("yyyy-MM-dd h.mm a", Locale.US).format(Date())

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun formatTimer(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun formatDuration(ms: Long): String = if (ms <= 0) "—" else formatTimer(ms)

    private fun timeLabel(pos: Long, total: Long) = "${formatTimer(pos)} / ${formatTimer(total)}"

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%d KB", bytes / 1024)
        else -> "$bytes B"
    }

    companion object {
        private const val REQ_PERMS = 10
        private const val REQ_CONSENT = 11
    }
}
