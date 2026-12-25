package com.example.acousticranger

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val AUDIO_RATE = 48_000
private const val MAX_RANGE_METERS = 8.0f
private const val CAPTURE_MS = 200
private const val PERMISSION_REQUEST = 201

private data class EchoPeak(
    val distanceMeters: Float,
    val delayMs: Float,
    val level: Float
)

private data class EchoFrame(
    val profile: FloatArray,
    val peaks: List<EchoPeak>,
    val sampleRate: Int = AUDIO_RATE,
    val maxRangeMeters: Float = MAX_RANGE_METERS,
    val sequence: Long
)

private data class MeasurementSettings(
    val centerHz: Int = 14_000,
    val levelPercent: Int = 45,
    val thresholdPercent: Int = 30,
    val intervalMs: Int = 250
)

class MainActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var settings = MeasurementSettings()
    @Volatile private var stopRequested = false
    @Volatile private var measuring = false
    private var worker: Thread? = null

    private lateinit var root: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var settingsPanel: LinearLayout
    private lateinit var actionRow: LinearLayout
    private lateinit var graphHeader: LinearLayout
    private lateinit var graph: EchoGraphView
    private lateinit var statusText: TextView
    private lateinit var detailsText: TextView
    private lateinit var startButton: Button
    private lateinit var fullscreenButton: Button
    private var fullScreen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFF10151D.toInt()
        window.navigationBarColor = 0xFF10151D.toInt()
        window.decorView.systemUiVisibility = 0
        buildInterface()
    }

    private fun buildInterface() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setBackgroundColor(0xFF10151D.toInt())
        }
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                view.setPadding(dp(14), bars.top + dp(8), dp(14), bars.bottom + dp(8))
                insets
            }
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(8))
        }
        topBar.addView(text("ЭхоРадар", 23f, 0xFFF4F7FB.toInt(), true))
        topBar.addView(text("Акустический дальномер · профиль одного импульса", 11f, 0xFF9BA8B8.toInt()))
        root.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        settingsPanel = cardColumn().apply {
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val rowOne = horizontalRow()
        val rowTwo = horizontalRow()
        addControl(rowOne, "Частота сигнала", 6_000, 19_000, settings.centerHz,
            { String.format(java.util.Locale.US, "%.1f кГц", it / 1000f) }) {
            settings = settings.copy(centerHz = it)
        }
        addControl(rowOne, "Уровень сигнала", 10, 70, settings.levelPercent, { "$it%" }) {
            settings = settings.copy(levelPercent = it)
        }
        addControl(rowTwo, "Порог отражения", 5, 70, settings.thresholdPercent, { "$it%" }) {
            settings = settings.copy(thresholdPercent = it)
        }
        addControl(rowTwo, "Интервал импульсов", 200, 600, settings.intervalMs, { "$it мс" }) {
            settings = settings.copy(intervalMs = it)
        }
        settingsPanel.addView(rowOne)
        settingsPanel.addView(rowTwo)
        root.addView(settingsPanel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        actionRow = horizontalRow().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(1), 0, dp(7))
        }
        startButton = Button(this).apply {
            text = "Начать измерение"
            isAllCaps = false
            setTextColor(0xFF07130F.toInt())
            setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF32D6B0.toInt()))
            setOnClickListener { onStartStopPressed() }
        }
        actionRow.addView(startButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        statusText = text("Ожидание запуска", 12f, 0xFF9BA8B8.toInt()).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        actionRow.addView(statusText, LinearLayout.LayoutParams(dp(132), -1))
        root.addView(actionRow, LinearLayout.LayoutParams(-1, -2))

        graphHeader = horizontalRow().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), 0, dp(4))
        }
        graphHeader.addView(text("ОТКЛИКИ · 0–${MAX_RANGE_METERS.toInt()} м", 12f, 0xFFE0E7EF.toInt(), true),
            LinearLayout.LayoutParams(0, -2, 1f))
        fullscreenButton = Button(this).apply {
            text = "⛶"
            textSize = 19f
            isAllCaps = false
            minWidth = dp(42)
            minimumWidth = dp(42)
            setPadding(0, 0, 0, 0)
            setTextColor(0xFFE5EDF5.toInt())
            setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF293747.toInt()))
            contentDescription = "Развернуть график на весь экран"
            setOnClickListener { toggleFullscreen() }
        }
        graphHeader.addView(fullscreenButton, LinearLayout.LayoutParams(dp(44), dp(38)))
        root.addView(graphHeader, LinearLayout.LayoutParams(-1, -2))

        graph = EchoGraphView(this).apply {
            setBackgroundColor(0xFF111A24.toInt())
            onPeakSelected = { peak, index ->
                detailsText.text = "Отклик #${index + 1}   ·   ${formatMeters(peak.distanceMeters)}   ·   ${String.format(java.util.Locale.US, "%.2f", peak.delayMs)} мс   ·   ${peak.level.roundToInt()}%"
            }
        }
        root.addView(graph, LinearLayout.LayoutParams(-1, 0, 1f))

        detailsText = text("Двойное касание по отмеченной точке — характеристики отражения", 11f, 0xFFB4C0CE.toInt()).apply {
            setPadding(dp(4), dp(8), dp(4), dp(3))
            minHeight = dp(28)
        }
        root.addView(detailsText, LinearLayout.LayoutParams(-1, -2))
    }

    private fun toggleFullscreen() {
        fullScreen = !fullScreen
        if (fullScreen) {
            topBar.visibility = View.GONE
            settingsPanel.visibility = View.GONE
            actionRow.visibility = View.GONE
            fullscreenButton.text = "×"
            fullscreenButton.contentDescription = "Вернуться к настройкам"
            graphHeader.getChildAt(0).let { (it as TextView).text = "ПОЛНЫЙ ЭКРАН · ТЕКУЩИЙ ИМПУЛЬС" }
        } else {
            topBar.visibility = View.VISIBLE
            settingsPanel.visibility = View.VISIBLE
            actionRow.visibility = View.VISIBLE
            fullscreenButton.text = "⛶"
            fullscreenButton.contentDescription = "Развернуть график на весь экран"
            graphHeader.getChildAt(0).let { (it as TextView).text = "ОТКЛИКИ · 0–${MAX_RANGE_METERS.toInt()} м" }
        }
        // The same graph view and audio worker remain alive; only layout changes.
        graph.requestLayout()
    }

    private fun onStartStopPressed() {
        if (measuring) {
            stopMeasurement()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST)
            return
        }
        startMeasurement()
    }

    private fun startMeasurement() {
        if (measuring) return
        stopRequested = false
        measuring = true
        startButton.text = "Остановить"
        statusText.text = "Подготовка…"
        detailsText.text = "Ожидание первого импульса…"
        worker = Thread({ runAudioLoop() }, "AcousticRanger-Audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun stopMeasurement() {
        stopRequested = true
        statusText.text = "Остановка…"
        startButton.isEnabled = false
    }

    private fun runAudioLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        var recorder: AudioRecord? = null
        var track: AudioTrack? = null
        var nativeHandle = 0L
        var seq = 0L
        try {
            val channelIn = AudioFormat.CHANNEL_IN_MONO
            val channelOut = AudioFormat.CHANNEL_OUT_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minRecordBytes = AudioRecord.getMinBufferSize(AUDIO_RATE, channelIn, encoding)
            val minTrackBytes = AudioTrack.getMinBufferSize(AUDIO_RATE, channelOut, encoding)
            if (minRecordBytes <= 0 || minTrackBytes <= 0) {
                throw IllegalStateException("Телефон не поддерживает аудиоформат 48 кГц / mono")
            }
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val unprocessedAvailable = Build.VERSION.SDK_INT >= 24 &&
                audioManager.getProperty(android.media.AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
                    .equals("true", ignoreCase = true)
            val inputSource = if (unprocessedAvailable) MediaRecorder.AudioSource.UNPROCESSED
                              else MediaRecorder.AudioSource.MIC
            val audioFormatIn = AudioFormat.Builder()
                .setSampleRate(AUDIO_RATE)
                .setChannelMask(channelIn)
                .setEncoding(encoding)
                .build()
            recorder = AudioRecord.Builder()
                .setAudioSource(inputSource)
                .setAudioFormat(audioFormatIn)
                .setBufferSizeInBytes(max(minRecordBytes * 3, AUDIO_RATE * 2 / 5))
                .build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("Не удалось открыть микрофон")
            }

            val audioFormatOut = AudioFormat.Builder()
                .setSampleRate(AUDIO_RATE)
                .setChannelMask(channelOut)
                .setEncoding(encoding)
                .build()
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(audioFormatOut)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(max(minTrackBytes * 2, 8192))
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                throw IllegalStateException("Не удалось открыть динамик")
            }
            track.setVolume(0.78f)

            val initial = settings
            nativeHandle = NativeDsp.nativeCreate(AUDIO_RATE, initial.centerHz, initial.levelPercent,
                initial.thresholdPercent, MAX_RANGE_METERS)
            recorder.startRecording()
            track.play()
            postStatus("Измерение активно")

            val discard = ShortArray(512)
            val capture = ShortArray(AUDIO_RATE * CAPTURE_MS / 1000)
            while (!stopRequested) {
                val startedAt = SystemClock.elapsedRealtime()
                val current = settings
                NativeDsp.nativeConfigure(nativeHandle, current.centerHz, current.levelPercent,
                    current.thresholdPercent)

                // Drain stale microphone samples so the next capture window is
                // associated with the pulse being sent in this cycle.
                while (!stopRequested) {
                    val drained = recorder.read(discard, 0, discard.size, AudioRecord.READ_NON_BLOCKING)
                    if (drained <= 0) break
                }
                if (stopRequested) break

                val pulse = NativeDsp.nativeMakePulse(nativeHandle)
                val written = track.write(pulse, 0, pulse.size, AudioTrack.WRITE_BLOCKING)
                if (written < 0) throw IllegalStateException("Ошибка воспроизведения аудио: $written")

                var received = 0
                while (received < capture.size && !stopRequested) {
                    val count = recorder.read(capture, received, min(1024, capture.size - received),
                        AudioRecord.READ_BLOCKING)
                    if (count < 0) throw IllegalStateException("Ошибка чтения микрофона: $count")
                    if (count > 0) received += count
                }
                if (stopRequested) break
                if (received < capture.size) capture.fill(0, received, capture.size)

                val processed = NativeDsp.nativeProcess(nativeHandle, capture)
                if (processed.size >= 3) {
                    val profileCount = processed[1].toInt().coerceIn(0, processed.size - 2)
                    val profile = processed.copyOfRange(2, 2 + profileCount)
                    val packedPeaks = NativeDsp.nativeGetPeaks(nativeHandle)
                    val peaks = ArrayList<EchoPeak>()
                    if (packedPeaks.isNotEmpty()) {
                        val numberOfPeaks = packedPeaks[0].toInt().coerceAtLeast(0)
                        for (i in 0 until numberOfPeaks) {
                            val base = 1 + i * 2
                            if (base + 1 >= packedPeaks.size) break
                            val relativeSamples = packedPeaks[base]
                            val level = packedPeaks[base + 1].coerceIn(0f, 1f)
                            val delayMs = relativeSamples * 1000f / AUDIO_RATE
                            val distance = relativeSamples * 343.0f / (2f * AUDIO_RATE)
                            peaks.add(EchoPeak(distance, delayMs, level * 100f))
                        }
                    }
                    seq += 1
                    val frame = EchoFrame(profile, peaks, sequence = seq)
                    mainHandler.post {
                        graph.setFrame(frame)
                        statusText.text = "Импульс $seq"
                        if (peaks.isEmpty()) {
                            detailsText.text = "Импульс $seq · отражённые пики ниже порога или не обнаружены"
                        } else {
                            detailsText.text = "Импульс $seq · найдено отражений: ${peaks.size} · двойное касание по точке для деталей"
                        }
                    }
                }

                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val pause = (current.intervalMs - elapsed).coerceAtLeast(0L)
                if (pause > 0L && !stopRequested) SystemClock.sleep(pause)
            }
        } catch (security: SecurityException) {
            postError("Нет разрешения на микрофон")
        } catch (error: Throwable) {
            postError(error.message ?: "Ошибка аудиоподсистемы")
        } finally {
            try { track?.pause() } catch (_: Throwable) { }
            try { track?.flush() } catch (_: Throwable) { }
            try { track?.release() } catch (_: Throwable) { }
            try { recorder?.stop() } catch (_: Throwable) { }
            try { recorder?.release() } catch (_: Throwable) { }
            if (nativeHandle != 0L) NativeDsp.nativeDestroy(nativeHandle)
            mainHandler.post {
                measuring = false
                stopRequested = false
                startButton.isEnabled = true
                startButton.text = "Начать измерение"
                if (statusText.text.toString() != "Ошибка") statusText.text = "Остановлено"
            }
        }
    }

    private fun postStatus(message: String) {
        mainHandler.post { statusText.text = message }
    }

    private fun postError(message: String) {
        mainHandler.post {
            statusText.text = "Ошибка"
            detailsText.text = message
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startMeasurement()
        } else if (requestCode == PERMISSION_REQUEST) {
            Toast.makeText(this, "Для измерения нужен доступ к микрофону", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        stopRequested = true
        super.onDestroy()
    }

    private fun addControl(
        row: LinearLayout,
        title: String,
        minValue: Int,
        maxValue: Int,
        initial: Int,
        formatter: (Int) -> String,
        onChanged: (Int) -> Unit
    ) {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(3), dp(5), dp(2))
        }
        val labelRow = horizontalRow().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        labelRow.addView(text(title, 10.5f, 0xFFB8C5D3.toInt()), LinearLayout.LayoutParams(0, -2, 1f))
        val value = text(formatter(initial), 10.5f, 0xFF32D6B0.toInt(), true)
        labelRow.addView(value)
        column.addView(labelRow)
        val seek = SeekBar(this).apply {
            max = maxValue - minValue
            progress = initial - minValue
            splitTrack = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val current = minValue + progress
                    value.text = formatter(current)
                    onChanged(current)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        column.addView(seek, LinearLayout.LayoutParams(-1, dp(30)))
        row.addView(column, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun cardColumn() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(0xFF1B2633.toInt(), 14)
    }

    private fun horizontalRow() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun rounded(color: Int, radiusDp: Int) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun formatMeters(value: Float): String = String.format(java.util.Locale.US, "%.2f м", value)
}

private class EchoGraphView(context: Context) : View(context) {
    var onPeakSelected: ((EchoPeak, Int) -> Unit)? = null
    private var profile = FloatArray(0)
    private var peaks: List<EchoPeak> = emptyList()
    private var sampleRate = AUDIO_RATE
    private var maxRange = MAX_RANGE_METERS
    private var selectedPeak = -1

    private val density = resources.displayMetrics.density
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF9AA9B9.toInt(); textSize = 10f * density }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF273543.toInt(); strokeWidth = 1f * density
    }
    private val tracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF32D6B0.toInt(); strokeWidth = 1.8f * density; style = Paint.Style.STROKE
    }
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFC56C.toInt(); style = Paint.Style.FILL }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB8C5D3.toInt(); textSize = 9f * density }
    private val path = Path()
    private val plot = RectF()

    private var xMin = 0f
    private var xMax = maxRange
    private var yMin = 0f
    private var yMax = 1f
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomAt(detector.focusX, detector.focusY, detector.scaleFactor)
            invalidate()
            return true
        }
    })
    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            selectNearestPeak(e.x, e.y)
            return true
        }
    })

    fun setFrame(frame: EchoFrame) {
        profile = frame.profile
        peaks = frame.peaks
        sampleRate = frame.sampleRate
        maxRange = frame.maxRangeMeters
        selectedPeak = -1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(0xFF111A24.toInt())
        val left = 51f * density
        val right = width - 12f * density
        val top = 14f * density
        val bottom = height - 34f * density
        if (right <= left || bottom <= top) return
        plot.set(left, top, right, bottom)

        val divisionsX = 4
        val divisionsY = 4
        for (i in 0..divisionsX) {
            val x = plot.left + plot.width() * i / divisionsX
            canvas.drawLine(x, plot.top, x, plot.bottom, gridPaint)
            val distance = xMin + (xMax - xMin) * i / divisionsX
            canvas.drawText(String.format(java.util.Locale.US, "%.1f", distance), x - 10f * density,
                plot.bottom + 16f * density, axisPaint)
        }
        for (i in 0..divisionsY) {
            val y = plot.bottom - plot.height() * i / divisionsY
            canvas.drawLine(plot.left, y, plot.right, y, gridPaint)
            val level = yMin + (yMax - yMin) * i / divisionsY
            canvas.drawText("${(level * 100).roundToInt()}%", 4f * density, y + 3f * density, axisPaint)
        }
        canvas.drawText("Уровень отражения", 5f * density, 10f * density, labelPaint)
        canvas.drawText("Расстояние, м", plot.centerX() - 33f * density, height - 5f * density, labelPaint)

        if (profile.isEmpty()) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF77889A.toInt(); textSize = 12f * density }
            canvas.drawText("Запусти измерение — здесь появится профиль импульса", plot.left + 8f * density,
                plot.centerY(), p)
            return
        }

        // Render min/max envelope per screen column so narrow echoes are not lost
        // when a long 200 ms capture is squeezed into a phone-sized graph.
        path.reset()
        val pixelWidth = max(1, plot.width().roundToInt())
        var hasPoint = false
        for (column in 0 until pixelWidth) {
            val d0 = xMin + (column.toFloat() / pixelWidth) * (xMax - xMin)
            val d1 = xMin + ((column + 1f) / pixelWidth) * (xMax - xMin)
            val i0 = floor(d0 / maxRange * (profile.size - 1)).toInt().coerceIn(0, profile.lastIndex)
            val i1 = ceil(d1 / maxRange * (profile.size - 1)).toInt().coerceIn(i0, profile.lastIndex)
            var maximum = 0f
            for (i in i0..i1) maximum = max(maximum, profile[i])
            val x = plot.left + column
            val y = mapY(maximum.coerceIn(0f, 1f))
            if (!hasPoint) {
                path.moveTo(x, y)
                hasPoint = true
            } else {
                path.lineTo(x, y)
            }
        }
        canvas.save()
        canvas.clipRect(plot)
        canvas.drawPath(path, tracePaint)

        for ((index, peak) in peaks.withIndex()) {
            val x = mapX(peak.distanceMeters)
            val y = mapY(peak.level / 100f)
            if (x < plot.left || x > plot.right || y < plot.top || y > plot.bottom) continue
            canvas.drawCircle(x, y, if (index == selectedPeak) 6.5f * density else 4f * density, peakPaint)
            if (index == selectedPeak) canvas.drawCircle(x, y, 9f * density, selectedPaint)
        }
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    panBy(dx, dy)
                    lastTouchX = event.x
                    lastTouchY = event.y
                    invalidate()
                } else if (event.pointerCount > 1) {
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun mapX(distance: Float): Float = plot.left + (distance - xMin) / (xMax - xMin) * plot.width()
    private fun mapY(level: Float): Float = plot.bottom - (level - yMin) / (yMax - yMin) * plot.height()

    private fun panBy(dx: Float, dy: Float) {
        if (plot.width() <= 0f || plot.height() <= 0f) return
        val spanX = xMax - xMin
        val spanY = yMax - yMin
        val shiftX = -dx / plot.width() * spanX
        val shiftY = dy / plot.height() * spanY
        xMin += shiftX
        xMax += shiftX
        yMin += shiftY
        yMax += shiftY
        constrainViewport()
    }

    private fun zoomAt(focusX: Float, focusY: Float, factor: Float) {
        if (plot.width() <= 0f || plot.height() <= 0f) return
        val anchorX = xMin + ((focusX - plot.left) / plot.width()).coerceIn(0f, 1f) * (xMax - xMin)
        val anchorY = yMax - ((focusY - plot.top) / plot.height()).coerceIn(0f, 1f) * (yMax - yMin)
        val newSpanX = ((xMax - xMin) / factor).coerceIn(0.15f, maxRange)
        val newSpanY = ((yMax - yMin) / factor).coerceIn(0.08f, 1.05f)
        val ratioX = ((anchorX - xMin) / (xMax - xMin)).coerceIn(0f, 1f)
        val ratioY = ((yMax - anchorY) / (yMax - yMin)).coerceIn(0f, 1f)
        xMin = anchorX - ratioX * newSpanX
        xMax = xMin + newSpanX
        yMax = anchorY + ratioY * newSpanY
        yMin = yMax - newSpanY
        constrainViewport()
    }

    private fun constrainViewport() {
        val spanX = xMax - xMin
        if (xMin < 0f) { xMin = 0f; xMax = spanX }
        if (xMax > maxRange) { xMax = maxRange; xMin = maxRange - spanX }
        val spanY = yMax - yMin
        if (yMin < 0f) { yMin = 0f; yMax = spanY }
        if (yMax > 1.05f) { yMax = 1.05f; yMin = 1.05f - spanY }
        yMin = yMin.coerceAtLeast(0f)
    }

    private fun selectNearestPeak(touchX: Float, touchY: Float) {
        if (peaks.isEmpty()) return
        var bestIndex = -1
        var bestDistance = Float.MAX_VALUE
        for ((index, peak) in peaks.withIndex()) {
            val dx = mapX(peak.distanceMeters) - touchX
            val dy = mapY(peak.level / 100f) - touchY
            val distance = dx * dx + dy * dy
            if (distance < bestDistance) {
                bestDistance = distance
                bestIndex = index
            }
        }
        if (bestIndex >= 0 && bestDistance <= (58f * density) * (58f * density)) {
            selectedPeak = bestIndex
            onPeakSelected?.invoke(peaks[bestIndex], bestIndex)
            invalidate()
        }
    }
}
