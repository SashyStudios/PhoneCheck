package com.sashystudios.phonecheck

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.telephony.TelephonyManager
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

class MainActivity : AppCompatActivity() {

    private val shareText = StringBuilder()
    private val diagShareText = StringBuilder()
    private val sectionTexts = mutableMapOf<String, StringBuilder>()
    private var currentSection = ""
    private var lastData: GatheredData? = null
    private var scrollRef: ScrollView? = null
    private var pendingScrollY = 0
    private var activeTest: BatteryTests.Cancelable? = null

    // ─────────────────────────────────────────────────────────────────────
    // EXPANDED CameraData — every capability Camera2 exposes
    // The key addition: sensorPixelArrayStr — this is the TRUE sensor MP
    // (JPEG output is often downsampled from a much higher pixel count)
    // ─────────────────────────────────────────────────────────────────────

    data class CameraData(
        val id: String,
        val facingStr: String,
        // Optics
        val apertureStr: String,
        val focalStr: String,
        val hasOis: Boolean,
        val minFocusStr: String,
        val hasFlash: Boolean,
        // JPEG max output
        val maxResStr: String,
        val maxMp: String,
        // TRUE sensor resolution (SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val sensorPixelArrayStr: String,
        val sensorArrayMp: String,
        // Physical sensor size in mm
        val physicalSizeStr: String,
        // RAW output (only if RAW supported)
        val rawMaxResStr: String,
        val rawMaxMp: String,
        // ISO and exposure
        val isoRangeStr: String,
        val exposureRangeStr: String,
        // Frame rates
        val maxFps: Int,
        val highSpeedStr: String,
        // Zoom
        val zoomRangeStr: String,
        val maxDigitalZoomStr: String,
        // AF modes
        val afModesStr: String,
        // All output formats (JPEG, RAW_SENSOR, RAW10, YUV, etc.)
        val supportedFormatsStr: String,
        // All capabilities flags decoded to names
        val capabilitiesStr: String,
        // Hardware level
        val hardwareLevel: String,
        val error: Boolean = false
    )

    data class CodecEntry(val label: String, val friendlyName: String, val mime: String)

    data class GatheredData(
        val gpuVendor: String,
        val gpuRenderer: String,
        val openGlVersion: String,
        val cpuFreq: String,
        val cameras: List<CameraData>,
        val cameraError: Boolean,
        val videoCodecs: List<CodecEntry>,
        val audioCodecs: List<CodecEntry>,
        val codecError: Boolean
    )

    // ─────────────────────────────────────────────────────────────────────
    // SENSOR NAME LOOKUP
    // ─────────────────────────────────────────────────────────────────────

    private val sensorTypeNames = mapOf(
        Sensor.TYPE_ACCELEROMETER to "Accelerometer",
        Sensor.TYPE_MAGNETIC_FIELD to "Magnetometer (Compass)",
        Sensor.TYPE_GYROSCOPE to "Gyroscope",
        Sensor.TYPE_LIGHT to "Ambient Light Sensor",
        Sensor.TYPE_PRESSURE to "Barometer",
        Sensor.TYPE_PROXIMITY to "Proximity Sensor",
        Sensor.TYPE_GRAVITY to "Gravity Sensor",
        Sensor.TYPE_LINEAR_ACCELERATION to "Linear Acceleration",
        Sensor.TYPE_ROTATION_VECTOR to "Rotation Vector",
        Sensor.TYPE_RELATIVE_HUMIDITY to "Humidity Sensor",
        Sensor.TYPE_AMBIENT_TEMPERATURE to "Ambient Temperature",
        Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED to "Uncalibrated Magnetometer",
        Sensor.TYPE_GAME_ROTATION_VECTOR to "Game Rotation Vector",
        Sensor.TYPE_GYROSCOPE_UNCALIBRATED to "Uncalibrated Gyroscope",
        Sensor.TYPE_SIGNIFICANT_MOTION to "Significant Motion Detector",
        Sensor.TYPE_STEP_DETECTOR to "Step Detector",
        Sensor.TYPE_STEP_COUNTER to "Step Counter (Pedometer)",
        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR to "Geomagnetic Rotation Vector",
        Sensor.TYPE_HEART_RATE to "Heart Rate Monitor",
        Sensor.TYPE_STATIONARY_DETECT to "Stationary Detector",
        Sensor.TYPE_MOTION_DETECT to "Motion Detector",
        Sensor.TYPE_HEART_BEAT to "Heart Beat Sensor",
        Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT to "Off-Body Detector",
        Sensor.TYPE_ACCELEROMETER_UNCALIBRATED to "Uncalibrated Accelerometer",
        Sensor.TYPE_HINGE_ANGLE to "Hinge Angle Sensor",
        Sensor.TYPE_HEAD_TRACKER to "Head Tracker",
        Sensor.TYPE_HEADING to "Heading Sensor"
    )

    private fun getFriendlySensorName(sensor: Sensor): String {
        sensorTypeNames[sensor.type]?.let { return "$it  [${sensor.name}]" }
        val raw = sensor.name.lowercase()
        val friendly = when {
            raw.contains("acc") && raw.contains("uncali") -> "Uncalibrated Accelerometer"
            raw.contains("acc") -> "Accelerometer"
            raw.contains("gyro") && raw.contains("uncali") -> "Uncalibrated Gyroscope"
            raw.contains("gyro") -> "Gyroscope"
            raw.contains("mag") && raw.contains("uncali") -> "Uncalibrated Magnetometer"
            raw.contains("mag") -> "Magnetometer (Compass)"
            raw.contains("baro") || raw.contains("pressure") || raw.contains("spl") -> "Barometer"
            raw.contains("als") || raw.contains("light") || raw.contains("veml") -> "Ambient Light Sensor"
            raw.contains("prox") || raw.endsWith("_ps") -> "Proximity Sensor"
            raw.contains("step_count") -> "Step Counter (Pedometer)"
            raw.contains("step_detect") && raw.contains("wakeup") -> "Step Detector (Wakeup)"
            raw.contains("step_detect") -> "Step Detector"
            raw.contains("gravity") -> "Gravity Sensor"
            raw.contains("linear_acc") -> "Linear Acceleration"
            raw.contains("geo") && raw.contains("rot") -> "Geomagnetic Rotation Vector"
            raw.contains("game") && raw.contains("rot") -> "Game Rotation Vector"
            raw.contains("rot_vec") || raw.contains("rotvec") -> "Rotation Vector"
            raw.contains("orient") -> "Orientation Sensor"
            raw.contains("tilt") -> "Tilt Detector"
            raw.contains("significant") -> "Significant Motion Detector"
            raw.contains("wake") -> "Wake Gesture Sensor"
            raw.contains("dev_orient") -> "Device Orientation"
            raw.contains("hx9") -> "SAR / Proximity Sensor"
            raw.contains("af6") -> "Autofocus Assist Sensor"
            else -> sensor.name
        }
        return "$friendly  [${sensor.name}]"
    }

    // ─────────────────────────────────────────────────────────────────────
    // LIFECYCLE
    // ─────────────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showLoadingScreen()
        Thread {
            val data = gatherHeavyData()
            runOnUiThread { buildUI(data) }
        }.start()
    }

    override fun onDestroy() {
        activeTest?.cancel()
        activeTest = null
        super.onDestroy()
    }

    private fun showLoadingScreen() {
        val scrollView = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#1A1A1A")) }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 48, 32, 48)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        container.addView(makeTitle("PhoneCheck"))
        container.addView(makeSubtitle("by Sashy Studios — Full Hardware Report"))
        container.addView(makeDivider())
        container.addView(TextView(this).apply {
            text = "⚙️  Scanning hardware..."
            textSize = 14f; setTextColor(Color.parseColor("#00FF88")); setPadding(0, 64, 0, 0)
            gravity = android.view.Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        })
        scrollView.addView(container); setContentView(scrollView)
    }

    // ─────────────────────────────────────────────────────────────────────
    // BACKGROUND DATA GATHERING
    // ─────────────────────────────────────────────────────────────────────

    private fun gatherHeavyData(): GatheredData {
        val gpuInfo = getGpuInfo()
        val openGlVersion = getOpenGlVersion()
        val cpuFreq = try {
            val freq = java.io.File("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            "${freq / 1000} MHz (${String.format("%.2f", freq / 1_000_000.0)} GHz)"
        } catch (e: Exception) { "Not accessible" }

        // ── EXPANDED camera scan ─────────────────────────────────────────
        var cameras = listOf<CameraData>()
        var cameraError = false
        try {
            val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cameras = cameraManager.cameraIdList.map { cameraId ->
                try {
                    val chars = cameraManager.getCameraCharacteristics(cameraId)
                    val facing = chars.get(CameraCharacteristics.LENS_FACING)
                    val facingStr = when (facing) {
                        CameraCharacteristics.LENS_FACING_BACK -> "Back"
                        CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                        else -> "Unknown"
                    }

                    // Optics
                    val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val focalStr = focalLengths?.joinToString(", ") { "%.2fmm".format(it) } ?: "Unknown"
                    val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                    val apertureStr = apertures?.joinToString(", ") { "f/%.1f".format(it) } ?: "Unknown"
                    val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    val hasOis = oisModes?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                    val minFocusDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                    val minFocusStr = when {
                        minFocusDiopters == null -> "Unknown"
                        minFocusDiopters == 0f -> "Fixed focus (infinity)"
                        else -> "%.2f m (min)".format(1f / minFocusDiopters)
                    }
                    val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false

                    // Capabilities
                    val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                    val capabilityNames = capabilities.map { cap ->
                        when (cap) {
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "Backward Compatible"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "Manual Sensor"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "Manual Post-Processing"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW Capture"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "Private Reprocessing"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "Burst Capture"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV Reprocessing"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "Depth Output"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "High Speed Video"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "Motion Tracking"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "Logical Multi-Camera"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "Monochrome"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "Secure Image"
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "System Camera"
                            11 -> "Read Sensor Data"
                            19 -> "Ultra High Resolution Sensor"
                            20 -> "Remosaic Reprocessing"
                            21 -> "Dynamic Range 10-bit (HDR10)"
                            22 -> "Stream Use Case"
                            else -> "Cap $cap"
                        }
                    }
                    val capabilitiesStr = if (capabilityNames.isEmpty()) "None" else capabilityNames.joinToString(", ")
                    val hasRaw = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

                    // Hardware level
                    val hardwareLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "Legacy"
                        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "Limited"
                        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "Full"
                        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "Level 3"
                        else -> "Unknown"
                    }

                    val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

                    // JPEG max output
                    val maxRes = streamMap?.getOutputSizes(android.graphics.ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
                    val maxResStr = maxRes?.let { "${it.width} x ${it.height}" } ?: "Unknown"
                    val maxMp = maxRes?.let { "%.1f MP".format(it.width * it.height / 1_000_000.0) } ?: ""

                    // TRUE sensor pixel array — SENSOR_INFO_PIXEL_ARRAY_SIZE
                    // This reveals actual sensor MP regardless of JPEG downsampling
                    val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    val sensorPixelArrayStr = pixelArray?.let { "${it.width} x ${it.height}" } ?: "Unknown"
                    val sensorArrayMp = pixelArray?.let { "%.1f MP".format(it.width * it.height / 1_000_000.0) } ?: ""

                    // Physical sensor size in mm
                    val physicalSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    val physicalSizeStr = physicalSize?.let { "%.2f x %.2f mm".format(it.width, it.height) } ?: "Unknown"

                    // RAW output sizes (if RAW supported)
                    var rawMaxResStr = "N/A"
                    var rawMaxMp = ""
                    if (hasRaw && streamMap != null) {
                        val rawSizes = streamMap.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR)
                        rawSizes?.maxByOrNull { it.width * it.height }?.let { rawMax ->
                            rawMaxResStr = "${rawMax.width} x ${rawMax.height}"
                            rawMaxMp = "%.1f MP".format(rawMax.width * rawMax.height / 1_000_000.0)
                        }
                    }

                    // ISO range
                    val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                    val isoRangeStr = isoRange?.let { "ISO ${it.lower} – ${it.upper}" } ?: "Unknown"

                    // Exposure time range
                    val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                    val exposureRangeStr = exposureRange?.let {
                        val minNs = it.lower
                        val maxNs = it.upper
                        val minStr = if (minNs < 1_000_000_000L) "1/${1_000_000_000L / minNs.coerceAtLeast(1L)}s" else "${minNs / 1_000_000_000L}s"
                        val maxStr = if (maxNs >= 1_000_000_000L) "${maxNs / 1_000_000_000L}s" else "1/${1_000_000_000L / maxNs.coerceAtLeast(1L)}s"
                        "$minStr – $maxStr"
                    } ?: "Unknown"

                    // Max FPS
                    val maxFps = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.maxOfOrNull { it.upper } ?: 0

                    // High speed video
                    val hasHighSpeed = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)
                    val highSpeedStr = if (hasHighSpeed && streamMap != null) {
                        val hsEntries = streamMap.highSpeedVideoSizes?.mapNotNull { size ->
                            streamMap.getHighSpeedVideoFpsRangesFor(size)?.maxOfOrNull { it.upper }?.let {
                                "${size.width}x${size.height}@${it}fps"
                            }
                        } ?: emptyList()
                        if (hsEntries.isEmpty()) "Supported" else hsEntries.joinToString(", ")
                    } else "Not supported"

                    // Zoom
                    val zoomRangeStr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                            "%.1fx – %.1fx".format(it.lower, it.upper)
                        } ?: "N/A"
                    } else "N/A (API 30+)"
                    val maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                    val maxDigitalZoomStr = maxDigitalZoom?.let { "%.1fx".format(it) } ?: "Unknown"

                    // AF modes
                    val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                    val afModesStr = afModes?.joinToString(", ") { mode ->
                        when (mode) {
                            CameraCharacteristics.CONTROL_AF_MODE_OFF -> "Manual"
                            CameraCharacteristics.CONTROL_AF_MODE_AUTO -> "Auto"
                            CameraCharacteristics.CONTROL_AF_MODE_MACRO -> "Macro"
                            CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO -> "Cont. Video"
                            CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE -> "Cont. Picture"
                            CameraCharacteristics.CONTROL_AF_MODE_EDOF -> "EDOF"
                            else -> "Mode $mode"
                        }
                    } ?: "Unknown"

                    // All output formats
                    val formatNames = mutableListOf<String>()
                    streamMap?.outputFormats?.forEach { format ->
                        when (format) {
                            android.graphics.ImageFormat.JPEG -> formatNames.add("JPEG")
                            android.graphics.ImageFormat.RAW_SENSOR -> formatNames.add("RAW_SENSOR")
                            android.graphics.ImageFormat.RAW10 -> formatNames.add("RAW10")
                            android.graphics.ImageFormat.RAW12 -> formatNames.add("RAW12")
                            android.graphics.ImageFormat.YUV_420_888 -> formatNames.add("YUV_420_888")
                            android.graphics.ImageFormat.DEPTH16 -> formatNames.add("DEPTH16")
                            android.graphics.ImageFormat.DEPTH_POINT_CLOUD -> formatNames.add("DEPTH_POINT_CLOUD")
                            0x26 -> if (Build.VERSION.SDK_INT >= 28) formatNames.add("HEIC")
                            else -> formatNames.add("Format $format")
                        }
                    }
                    val supportedFormatsStr = if (formatNames.isEmpty()) "Unknown" else formatNames.joinToString(", ")

                    CameraData(
                        id = cameraId, facingStr = facingStr,
                        apertureStr = apertureStr, focalStr = focalStr, hasOis = hasOis, minFocusStr = minFocusStr, hasFlash = hasFlash,
                        maxResStr = maxResStr, maxMp = maxMp,
                        sensorPixelArrayStr = sensorPixelArrayStr, sensorArrayMp = sensorArrayMp,
                        physicalSizeStr = physicalSizeStr,
                        rawMaxResStr = rawMaxResStr, rawMaxMp = rawMaxMp,
                        isoRangeStr = isoRangeStr, exposureRangeStr = exposureRangeStr,
                        maxFps = maxFps, highSpeedStr = highSpeedStr,
                        zoomRangeStr = zoomRangeStr, maxDigitalZoomStr = maxDigitalZoomStr,
                        afModesStr = afModesStr,
                        supportedFormatsStr = supportedFormatsStr,
                        capabilitiesStr = capabilitiesStr,
                        hardwareLevel = hardwareLevel
                    )
                } catch (e: Exception) {
                    CameraData(
                        id = cameraId, facingStr = "Unknown",
                        apertureStr = "Error", focalStr = "Error", hasOis = false, minFocusStr = "Error", hasFlash = false,
                        maxResStr = "Error reading specs", maxMp = "",
                        sensorPixelArrayStr = "Error", sensorArrayMp = "",
                        physicalSizeStr = "Error", rawMaxResStr = "N/A", rawMaxMp = "",
                        isoRangeStr = "Error", exposureRangeStr = "Error",
                        maxFps = 0, highSpeedStr = "Error",
                        zoomRangeStr = "Error", maxDigitalZoomStr = "Error",
                        afModesStr = "Error", supportedFormatsStr = "Error",
                        capabilitiesStr = "Error", hardwareLevel = "Unknown", error = true
                    )
                }
            }
        } catch (e: Exception) { cameraError = true }

        // Codec enumeration
        var videoCodecs = listOf<CodecEntry>()
        var audioCodecs = listOf<CodecEntry>()
        var codecError = false
        try {
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            val codecs = codecList.codecInfos.filter { !it.isEncoder }
            val mimeTypes = codecs.flatMap { it.supportedTypes.toList() }.distinct().sorted()
            val codecFriendly = mapOf(
                "video/avc" to "H.264 (AVC)", "video/hevc" to "H.265 (HEVC)", "video/av01" to "AV1",
                "video/vp8" to "VP8", "video/vp9" to "VP9", "video/mp4v-es" to "MPEG-4",
                "video/3gpp" to "H.263", "video/apv" to "APV (Professional Video)",
                "audio/mp4a-latm" to "AAC", "audio/mpeg" to "MP3", "audio/vorbis" to "Vorbis",
                "audio/opus" to "Opus", "audio/flac" to "FLAC", "audio/raw" to "PCM Raw",
                "audio/g711-alaw" to "G.711 A-Law", "audio/g711-mlaw" to "G.711 μ-Law",
                "audio/alac" to "ALAC (Apple Lossless)", "audio/iamf" to "IAMF (Immersive Audio)",
                "audio/amr-wb" to "AMR-WB (Wideband)", "audio/3gpp" to "AMR-NB"
            )
            videoCodecs = mimeTypes.filter { it.startsWith("video/") }.map { mime ->
                CodecEntry("✅ Video", codecFriendly[mime] ?: mime, mime)
            }
            audioCodecs = mimeTypes.filter { it.startsWith("audio/") }.take(10).map { mime ->
                CodecEntry("✅ Audio", codecFriendly[mime] ?: mime, mime)
            }
        } catch (e: Exception) { codecError = true }

        return GatheredData(gpuInfo.first, gpuInfo.second, openGlVersion, cpuFreq, cameras, cameraError, videoCodecs, audioCodecs, codecError)
    }

    // ─────────────────────────────────────────────────────────────────────
    // UI BUILD
    // ─────────────────────────────────────────────────────────────────────

    private fun buildUI(data: GatheredData) {
        lastData = data
        shareText.clear(); diagShareText.clear()
        val scrollView = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#1A1A1A")) }
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 48, 32, 48) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        container.addView(makeTitle("PhoneCheck"))
        container.addView(makeSubtitle("by Sashy Studios — Full Hardware Report"))
        shareText.append("📱 PhoneCheck by Sashy Studios\nsashystudios.com\n\n")
        container.addView(makeDivider())

        // DEVICE
        container.addView(makeSectionHeader("📱 Device"))
        shareText.append("── DEVICE ──\n")
        container.addView(makeRow("Brand", Build.BRAND))
        container.addView(makeRow("Model", Build.MODEL))
        container.addView(makeRow("Manufacturer", Build.MANUFACTURER))
        container.addView(makeRow("Android Version", Build.VERSION.RELEASE))
        container.addView(makeRow("API Level", Build.VERSION.SDK_INT.toString()))
        container.addView(makeRow("Security Patch", Build.VERSION.SECURITY_PATCH, includeInShare = false))
        container.addView(makeRow("Build Type", Build.TYPE))
        container.addView(makeDivider())

        // PROCESSOR
        container.addView(makeSectionHeader("⚡ Processor"))
        shareText.append("\n── PROCESSOR ──\n")
        container.addView(makeRow("Chipset", Build.HARDWARE))
        container.addView(makeRow("Board", Build.BOARD))
        container.addView(makeRow("CPU Cores", Runtime.getRuntime().availableProcessors().toString()))
        container.addView(makeRow("Primary ABI", Build.SUPPORTED_ABIS.firstOrNull() ?: "Unknown"))
        container.addView(makeRow("All ABIs", Build.SUPPORTED_ABIS.joinToString(", ")))
        container.addView(makeRow("Max CPU Frequency", data.cpuFreq))
        container.addView(makeDivider())

        // GPU
        container.addView(makeSectionHeader("🎮 GPU & Graphics"))
        shareText.append("\n── GPU & GRAPHICS ──\n")
        container.addView(makeRow("GPU Vendor", data.gpuVendor))
        container.addView(makeRow("GPU Renderer", data.gpuRenderer))
        container.addView(makeRow("OpenGL ES Version", data.openGlVersion))
        val pm = packageManager
        val vulkanLevel = when {
            pm.hasSystemFeature("android.hardware.vulkan.level", 1) -> "Vulkan 1.1+"
            pm.hasSystemFeature("android.hardware.vulkan.level", 0) -> "Vulkan 1.0"
            pm.hasSystemFeature("android.hardware.vulkan.level") -> "Vulkan Supported"
            else -> "Not Supported"
        }
        container.addView(makeRow("Vulkan", vulkanLevel))
        container.addView(makeDivider())

        // RAM
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024 * 1024)
        val availRamMb = memInfo.availMem / (1024 * 1024)
        val usedRamMb = totalRamMb - availRamMb
        val ramUsedPct = (usedRamMb * 100 / totalRamMb).toInt()
        container.addView(makeSectionHeader("🧠 Memory (RAM)"))
        shareText.append("\n── RAM ──\n")
        container.addView(makeRow("Total RAM", "${totalRamMb} MB (${totalRamMb / 1024} GB)"))
        container.addView(makeRow("Used RAM", "${usedRamMb} MB (${ramUsedPct}%)"))
        container.addView(makeRow("Available RAM", "${availRamMb} MB"))
        container.addView(makeRow("Low Memory State", if (memInfo.lowMemory) "⚠️ Yes" else "✅ No"))
        container.addView(makeDivider())

        // STORAGE
        val internalStats = StatFs(Environment.getDataDirectory().path)
        val totalStorageGb = internalStats.totalBytes / (1024 * 1024 * 1024)
        val freeStorageGb = internalStats.freeBytes / (1024 * 1024 * 1024)
        val usedStorageGb = totalStorageGb - freeStorageGb
        val storagePct = (usedStorageGb * 100 / totalStorageGb).toInt()
        container.addView(makeSectionHeader("💾 Storage"))
        shareText.append("\n── STORAGE ──\n")
        container.addView(makeRow("Total Internal", "${totalStorageGb} GB"))
        container.addView(makeRow("Used", "${usedStorageGb} GB (${storagePct}%)"))
        container.addView(makeRow("Free", "${freeStorageGb} GB"))
        container.addView(makeDivider())

        // DISPLAY
        val displayMetrics = DisplayMetrics()
        @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(displayMetrics)
        val widthPx = displayMetrics.widthPixels; val heightPx = displayMetrics.heightPixels
        val density = displayMetrics.density; val dpi = displayMetrics.densityDpi
        val refreshRate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "${display?.refreshRate?.toInt()} Hz"
        else { @Suppress("DEPRECATION") "${windowManager.defaultDisplay.refreshRate.toInt()} Hz" }
        val supportedRates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            display?.supportedModes?.map { "${it.refreshRate.toInt()}Hz" }?.distinct()?.sorted()?.joinToString(", ") ?: "Unknown"
        else "Unknown"
        container.addView(makeSectionHeader("🖥️ Display"))
        shareText.append("\n── DISPLAY ──\n")
        container.addView(makeRow("Resolution", "${widthPx} x ${heightPx} px"))
        container.addView(makeRow("Density", "${density}x — ${dpi} DPI"))
        container.addView(makeRow("Refresh Rate", refreshRate))
        container.addView(makeRow("Supported Rates", supportedRates))
        container.addView(makeDivider())

        // CAMERAS — fully expanded
        container.addView(makeSectionHeader("📷 Cameras"))
        shareText.append("\n── CAMERAS ──\n")
        buildCameraSection(container, data.cameras, data.cameraError)
        container.addView(makeDivider())

        // BATTERY
        val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val batteryLevel = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val batteryScale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (batteryLevel >= 0 && batteryScale > 0) batteryLevel * 100 / batteryScale else -1
        buildBatterySection(container, batteryIntent, batteryPct)
        container.addView(makeDivider())

        // NETWORK
        val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivityManager.activeNetwork
        val networkCaps = connectivityManager.getNetworkCapabilities(network)
        val hasWifi = networkCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hasCellular = networkCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val downSpeed = networkCaps?.linkDownstreamBandwidthKbps?.let { "${it / 1000} Mbps" } ?: "Unknown"
        val upSpeed = networkCaps?.linkUpstreamBandwidthKbps?.let { "${it / 1000} Mbps" } ?: "Unknown"
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiInfo = wifiManager.connectionInfo
        val wifiSignal = WifiManager.calculateSignalLevel(wifiInfo.rssi, 5)
        val wifiStandard = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            when (wifiInfo.wifiStandard) {
                4 -> "WiFi 4 (802.11n)"; 5 -> "WiFi 5 (802.11ac)"; 6 -> "WiFi 6 (802.11ax)"
                7 -> "WiFi 6E (802.11ax 6GHz)"; 8 -> "WiFi 7 (802.11be)"; else -> "Unknown"
            }
        } else "Unknown"
        val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val networkType = try {
            when (telephonyManager.dataNetworkType) {
                TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"; TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
                TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP -> "3G HSPA+"
                TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GPRS -> "2G"; else -> "Unknown"
            }
        } catch (e: SecurityException) { "Permission Required" }
        val btVersion = when {
            pm.hasSystemFeature("android.hardware.bluetooth_le") && Build.VERSION.SDK_INT >= 33 -> "Bluetooth 5.3+"
            pm.hasSystemFeature("android.hardware.bluetooth_le") && Build.VERSION.SDK_INT >= 31 -> "Bluetooth 5.2+"
            pm.hasSystemFeature("android.hardware.bluetooth_le") && Build.VERSION.SDK_INT >= 26 -> "Bluetooth 5.0+"
            pm.hasSystemFeature("android.hardware.bluetooth_le") -> "Bluetooth LE"
            pm.hasSystemFeature("android.hardware.bluetooth") -> "Bluetooth Classic"; else -> "Not Supported"
        }
        container.addView(makeSectionHeader("📡 Network & Connectivity"))
        shareText.append("\n── NETWORK ──\n")
        container.addView(makeRow("WiFi", if (hasWifi) "✅ Connected" else "❌ Not Connected"))
        container.addView(makeRow("WiFi Standard", wifiStandard))
        container.addView(makeRow("WiFi Signal", "$wifiSignal / 5 bars"))
        container.addView(makeRow("Down Speed", downSpeed))
        container.addView(makeRow("Up Speed", upSpeed))
        container.addView(makeRow("Cellular", if (hasCellular) "✅ Connected" else "❌ Not Connected"))
        container.addView(makeRow("Network Type", networkType))
        container.addView(makeRow("Bluetooth", btVersion))
        container.addView(makeRow("NFC", if (pm.hasSystemFeature("android.hardware.nfc")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("WiFi Direct", if (pm.hasSystemFeature("android.hardware.wifi.direct")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("USB Host", if (pm.hasSystemFeature("android.hardware.usb.host")) "✅ Yes" else "❌ No"))
        container.addView(makeDivider())

        // AUDIO
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        container.addView(makeSectionHeader("🔊 Audio"))
        shareText.append("\n── AUDIO ──\n")
        container.addView(makeRow("Max Volume Steps", audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toString()))
        container.addView(makeRow("Wired Headphones", if (audioManager.isWiredHeadsetOn) "✅ Connected" else "❌ Not Connected"))
        container.addView(makeRow("Bluetooth Audio", if (audioManager.isBluetoothA2dpOn) "✅ Connected" else "❌ Not Connected"))
        container.addView(makeRow("Low Latency Audio", if (pm.hasSystemFeature("android.hardware.audio.low_latency")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("Pro Audio", if (pm.hasSystemFeature("android.hardware.audio.pro")) "✅ Yes" else "❌ No"))
        container.addView(makeDivider())

        // CODECS
        container.addView(makeSectionHeader("🎬 Video & Audio Codecs"))
        shareText.append("\n── CODECS ──\n")
        buildCodecSection(container, data.videoCodecs, data.audioCodecs, data.codecError)
        container.addView(makeDivider())

        // SENSORS
        val sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val allSensors = sensorManager.getSensorList(Sensor.TYPE_ALL)
        container.addView(makeSectionHeader("🔬 Sensors (${allSensors.size} detected)"))
        shareText.append("\n── SENSORS (${allSensors.size} detected) ──\n")
        allSensors.sortedBy { getFriendlySensorName(it) }.forEach { sensor ->
            val displayName = getFriendlySensorName(sensor)
            val shareName = displayName.replace(Regex("""\s{2}\[.*?]"""), "").trim()
            container.addView(makeRow("✓", displayName, shareValue = shareName))
        }
        container.addView(makeDivider())

        // HARDWARE FEATURES
        container.addView(makeSectionHeader("🛠️ Hardware Features"))
        shareText.append("\n── HARDWARE FEATURES ──\n")
        container.addView(makeRow("Fingerprint", if (pm.hasSystemFeature("android.hardware.fingerprint")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("Face Unlock", if (pm.hasSystemFeature("android.hardware.biometrics.face")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("GPS", if (pm.hasSystemFeature("android.hardware.location.gps")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("Gyroscope", if (pm.hasSystemFeature("android.hardware.sensor.gyroscope")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("Barometer", if (pm.hasSystemFeature("android.hardware.sensor.barometer")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("Step Counter", if (pm.hasSystemFeature("android.hardware.sensor.stepcounter")) "✅ Yes" else "❌ No"))
        container.addView(makeRow("Vulkan", vulkanLevel))
        container.addView(makeRow("OpenGL ES", data.openGlVersion))
        container.addView(makeDivider())

        // DIAGNOSTICS
        container.addView(makeSectionHeader("🩺 Phone Diagnostics"))
        diagShareText.append("🩺 PhoneCheck Diagnostics\n${Build.BRAND} ${Build.MODEL} — Android ${Build.VERSION.RELEASE}\n\n")
        buildDiagnosticsSection(container, memInfo, internalStats, batteryIntent, networkCaps, wifiSignal, batteryPct, batteryLevel, batteryScale)
        container.addView(makeDivider())

        // SEEKSHOT CALLOUT (hidden until SeekShot is ready to be advertised; set showSeekShotCallout to true to bring it back)
        if (showSeekShotCallout) {
            container.addView(makeSeekShotCallout())
            container.addView(makeDivider())
        }

        // BUTTONS
        shareText.append("\n📱 Checked with PhoneCheck by Sashy Studios\nsashystudios.com\n")
        diagShareText.append("\n📱 PhoneCheck by Sashy Studios — sashystudios.com\n")

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 24, 0, 12) }
        }
        buttonRow.addView(Button(this).apply {
            text = "🔄 Refresh"; textSize = 12f; setTextColor(Color.parseColor("#00FF88")); setBackgroundColor(Color.parseColor("#333333"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(0, 0, 4, 0) }
            setOnClickListener { showLoadingScreen(); Thread { val d = gatherHeavyData(); runOnUiThread { buildUI(d) } }.start() }
        })
        buttonRow.addView(Button(this).apply {
            text = "📤 Share Specs"; textSize = 12f; setTextColor(Color.parseColor("#1A1A1A")); setBackgroundColor(Color.parseColor("#00FF88"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(4, 0, 4, 0) }
            setOnClickListener { shareSpecs() }
        })
        buttonRow.addView(Button(this).apply {
            text = "🩺 Share Diag"; textSize = 12f; setTextColor(Color.parseColor("#1A1A1A")); setBackgroundColor(Color.parseColor("#00AAFF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(4, 0, 0, 0) }
            setOnClickListener { shareDiag() }
        })
        container.addView(buttonRow)
        container.addView(makeFooter("PhoneCheck by Sashy Studios\nsashystudios.com"))
        scrollView.addView(container); setContentView(scrollView)
        scrollRef = scrollView
        val restoreY = pendingScrollY; pendingScrollY = 0
        if (restoreY > 0) scrollView.post { scrollView.scrollTo(0, restoreY) }
    }

    // ─────────────────────────────────────────────────────────────────────
    // EXPANDED CAMERA SECTION DISPLAY
    // ─────────────────────────────────────────────────────────────────────

    private fun buildCameraSection(container: LinearLayout, cameras: List<CameraData>, cameraError: Boolean) {
        if (cameraError) { container.addView(makeRow("Cameras", "Error reading camera info")); return }
        container.addView(makeRow("Total Cameras", "${cameras.size} detected"))
        for (cam in cameras) {
            if (cam.error) { container.addView(makeRow("Camera ${cam.id}", "Error reading specs")); continue }
            container.addView(makeSectionSubHeader("Camera ${cam.id} — ${cam.facingStr}"))
            // Optics
            container.addView(makeRow("Aperture", cam.apertureStr))
            container.addView(makeRow("Focal Length", cam.focalStr))
            container.addView(makeRow("OIS", if (cam.hasOis) "✅ Yes" else "❌ No"))
            container.addView(makeRow("Min Focus Distance", cam.minFocusStr))
            container.addView(makeRow("Flash", if (cam.hasFlash) "✅ Yes" else "❌ No"))
            // Sensor resolution — key for answering the 108MP question
            container.addView(makeRow("Sensor Pixel Array", "${cam.sensorPixelArrayStr} (${cam.sensorArrayMp})"))
            container.addView(makeRow("Physical Sensor Size", cam.physicalSizeStr))
            // JPEG output
            container.addView(makeRow("Max JPEG Output", "${cam.maxResStr} (${cam.maxMp})"))
            // RAW
            if (cam.rawMaxResStr != "N/A") {
                container.addView(makeRow("Max RAW Output", "${cam.rawMaxResStr} (${cam.rawMaxMp})"))
            } else {
                container.addView(makeRow("RAW Support", "❌ No"))
            }
            // Exposure / ISO
            container.addView(makeRow("ISO Range", cam.isoRangeStr))
            container.addView(makeRow("Exposure Range", cam.exposureRangeStr))
            // FPS
            container.addView(makeRow("Max FPS", "${cam.maxFps}fps"))
            container.addView(makeRow("High Speed Video", cam.highSpeedStr))
            // Zoom
            container.addView(makeRow("Zoom Ratio Range", cam.zoomRangeStr))
            container.addView(makeRow("Max Digital Zoom", cam.maxDigitalZoomStr))
            // AF / formats / capabilities
            container.addView(makeRow("AF Modes", cam.afModesStr))
            container.addView(makeRow("Output Formats", cam.supportedFormatsStr))
            container.addView(makeRow("Capabilities", cam.capabilitiesStr))
            container.addView(makeRow("Hardware Level", cam.hardwareLevel))

            // Share log — full detail
            shareText.append("\nCamera ${cam.id} (${cam.facingStr})\n")
            shareText.append("  Aperture: ${cam.apertureStr} | Focal: ${cam.focalStr} | OIS: ${if (cam.hasOis) "Yes" else "No"}\n")
            shareText.append("  Min Focus: ${cam.minFocusStr} | Flash: ${if (cam.hasFlash) "Yes" else "No"}\n")
            shareText.append("  Sensor Pixel Array: ${cam.sensorPixelArrayStr} (${cam.sensorArrayMp})\n")
            shareText.append("  Physical Size: ${cam.physicalSizeStr}\n")
            shareText.append("  JPEG Max: ${cam.maxResStr} (${cam.maxMp})\n")
            if (cam.rawMaxResStr != "N/A") shareText.append("  RAW Max: ${cam.rawMaxResStr} (${cam.rawMaxMp})\n")
            shareText.append("  ISO: ${cam.isoRangeStr} | Exposure: ${cam.exposureRangeStr}\n")
            shareText.append("  Max FPS: ${cam.maxFps}fps\n")
            shareText.append("  High Speed: ${cam.highSpeedStr}\n")
            shareText.append("  Zoom: ${cam.zoomRangeStr} | Digital: ${cam.maxDigitalZoomStr}\n")
            shareText.append("  AF: ${cam.afModesStr}\n")
            shareText.append("  Formats: ${cam.supportedFormatsStr}\n")
            shareText.append("  Capabilities: ${cam.capabilitiesStr}\n")
            shareText.append("  Hardware Level: ${cam.hardwareLevel}\n")
        }
    }

    private fun buildCodecSection(container: LinearLayout, videoCodecs: List<CodecEntry>, audioCodecs: List<CodecEntry>, codecError: Boolean) {
        if (codecError) { container.addView(makeRow("Codecs", "Error reading codec info")); return }
        videoCodecs.forEach { codec -> container.addView(makeRow("✅ Video", "${codec.friendlyName}  [${codec.mime}]")) }
        audioCodecs.forEach { codec -> container.addView(makeRow("✅ Audio", "${codec.friendlyName}  [${codec.mime}]")) }
    }

    private fun buildDiagnosticsSection(container: LinearLayout, memInfo: ActivityManager.MemoryInfo, internalStats: StatFs,
                                        batteryIntent: Intent?, networkCaps: NetworkCapabilities?, wifiSignal: Int, batteryPct: Int, batteryLevel: Int, batteryScale: Int) {
        container.addView(makeDiagHeader("🔋 Battery"))
        val batteryHealthRaw = batteryIntent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1
        val batteryStatusRaw = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val batteryTempRaw = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val tempC = if (batteryTempRaw >= 0) batteryTempRaw / 10.0 else -1.0
        val isCharging = batteryStatusRaw == BatteryManager.BATTERY_STATUS_CHARGING
        when {
            tempC < 0 -> addDiag(container, "⚠️", "Temperature", "Unable to read temperature.")
            tempC < 20 -> addDiag(container, "⚠️", "Temperature Cold", "${tempC}°C — Battery is cold. Charging will be slower than normal.")
            tempC <= 38 -> addDiag(container, "✅", "Temperature Normal", "${tempC}°C — Healthy range.")
            tempC <= 45 -> addDiag(container, "⚠️", "Temperature Warm", "${tempC}°C — Remove case and stop fast charging if possible.")
            else -> addDiag(container, "❌", "Temperature HIGH", "${tempC}°C — STOP CHARGING IMMEDIATELY. Let phone cool in a ventilated area.")
        }
        when (batteryHealthRaw) {
            BatteryManager.BATTERY_HEALTH_GOOD -> addDiag(container, "✅", "Battery Health", "Good — No action needed.")
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> addDiag(container, "❌", "Battery Health", "Overheating — Stop charging, cool down the device.")
            BatteryManager.BATTERY_HEALTH_DEAD -> addDiag(container, "❌", "Battery Health", "Battery is dead — Replacement needed.")
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> addDiag(container, "❌", "Battery Health", "Over voltage detected — Use only the original charger.")
            BatteryManager.BATTERY_HEALTH_COLD -> addDiag(container, "⚠️", "Battery Health", "Battery too cold — Warm the phone up before charging.")
            else -> addDiag(container, "⚠️", "Battery Health", "Unknown status — Consider a full charge cycle to recalibrate.")
        }
        when {
            batteryPct in 20..80 -> addDiag(container, "✅", "Charge Level Optimal", "${batteryPct}% — Ideal range.")
            batteryPct > 95 && isCharging -> addDiag(container, "⚠️", "Stop Charging Soon", "${batteryPct}% — Keeping Li-ion at 100% for extended periods degrades capacity.")
            batteryPct < 5 -> addDiag(container, "❌", "Critical Battery", "${batteryPct}% — Charge immediately.")
            batteryPct < 20 -> addDiag(container, "⚠️", "Charge Level Low", "${batteryPct}% — Charge soon.")
            else -> addDiag(container, "✅", "Charge Level Good", "${batteryPct}% — Looking good.")
        }
        container.addView(makeDiagHeader("🧠 Memory"))
        val totalRamMb = memInfo.totalMem / (1024 * 1024); val availRamMb = memInfo.availMem / (1024 * 1024)
        val ramUsedPct = ((totalRamMb - availRamMb) * 100 / totalRamMb).toInt()
        when {
            memInfo.lowMemory -> addDiag(container, "❌", "RAM Critical", "System is in low memory state. Close apps immediately.")
            ramUsedPct > 90 -> addDiag(container, "⚠️", "RAM Very High", "${ramUsedPct}% used — Close background apps to improve performance.")
            ramUsedPct > 75 -> addDiag(container, "⚠️", "RAM High", "${ramUsedPct}% used — Consider closing unused apps.")
            else -> addDiag(container, "✅", "RAM Normal", "${ramUsedPct}% used — Memory usage is healthy.")
        }
        container.addView(makeDiagHeader("💾 Storage"))
        val freeStorageGb = internalStats.freeBytes / (1024 * 1024 * 1024); val totalStorageGb = internalStats.totalBytes / (1024 * 1024 * 1024)
        val storageUsedPct = ((totalStorageGb - freeStorageGb) * 100 / totalStorageGb).toInt()
        when {
            storageUsedPct > 95 -> addDiag(container, "❌", "Storage Critical", "${storageUsedPct}% full — ${freeStorageGb}GB free.")
            storageUsedPct > 85 -> addDiag(container, "⚠️", "Storage Low", "${storageUsedPct}% full — Free up space soon.")
            else -> addDiag(container, "✅", "Storage Healthy", "${storageUsedPct}% used — ${freeStorageGb}GB free.")
        }
        container.addView(makeDiagHeader("📡 Network"))
        if (networkCaps == null) {
            addDiag(container, "❌", "No Connection", "No active network detected.")
        } else {
            when {
                wifiSignal >= 4 -> addDiag(container, "✅", "WiFi Signal Strong", "$wifiSignal/5 bars — Excellent.")
                wifiSignal >= 2 -> addDiag(container, "⚠️", "WiFi Signal Fair", "$wifiSignal/5 bars — Move closer to your router.")
                else -> addDiag(container, "❌", "WiFi Signal Weak", "$wifiSignal/5 bars — Very weak.")
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // BATTERY SECTION (uses BatteryDiagnostics.kt)
    // ─────────────────────────────────────────────────────────────────────

    private fun buildBatterySection(container: LinearLayout, batteryIntent: Intent?, batteryPct: Int) {
        val batteryStatus = when (batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "⚡ Charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "✅ Full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not Charging"
            else -> "Unknown"
        }
        val batteryHealth = when (batteryIntent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "✅ Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "⚠️ Overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "❌ Dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "⚠️ Over Voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "⚠️ Cold"
            else -> "Unknown"
        }
        val batteryTech = batteryIntent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "Unknown"
        val batteryTemp = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.let { if (it >= 0) "${it / 10.0}°C" else "Unknown" } ?: "Unknown"
        val batteryVoltage = batteryIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)?.let { if (it > 0) "${it / 1000.0}V" else "Unknown" } ?: "Unknown"

        BatteryHistory.record(this, batteryIntent)
        val savedMah = BatteryDiagnostics.getRatedMah(this)
        val configuredMah = if (savedMah == null) BatteryDiagnostics.configuredMah(this) else null
        val ratedMah = savedMah ?: configuredMah
        val r = BatteryDiagnostics.analyze(this, batteryIntent, ratedMah)
        val h = r.history
        val isPlugged = r.plugLabel != "Not plugged in"

        container.addView(makeSectionHeader("🔋 Battery"))
        shareText.append("\n── BATTERY ──\n")

        // Verdict first, with the reasons and next steps right under it
        val verdictRow = makeRow("Verdict", "${r.verdict.icon} ${r.verdict.label}")
        (verdictRow.getChildAt(1) as TextView).apply {
            setTextColor(Color.parseColor(r.verdict.colorHex)); textSize = 14f
            typeface = android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.BOLD)
        }
        container.addView(verdictRow)
        r.reasons.forEachIndexed { i, reason -> container.addView(makeRow("Reason ${i + 1}", reason)) }
        r.steps.forEachIndexed { i, step -> container.addView(makeRow("Next Step ${i + 1}", step)) }

        // Charging doctor: guided tests and what they found
        container.addView(makeSectionSubHeader("Charging Doctor"))
        for ((label, key) in listOf("Wired Test" to "wired", "Wireless Test" to "wireless", "Stress Test" to "stress")) {
            val summary = BatteryTests.describeRecord(this, key)
            val canReopen = summary != null && BatteryTests.hasReport(this, key)
            val shown = if (canReopen) "$summary  (tap for details)" else (summary ?: "Not run yet")
            val testRow = makeRow(label, shown, true, summary ?: "Not run yet")
            if (canReopen) {
                (testRow.getChildAt(1) as TextView).setTextColor(Color.parseColor("#00AAFF"))
                testRow.setOnClickListener { BatteryTests.showSavedReport(this, key) }
            }
            container.addView(testRow)
            BatteryTests.reportShareLines(this, key)?.forEach { line ->
                val entry = "  - $line\n"
                shareText.append(entry)
                if (currentSection.isNotEmpty()) sectionTexts[currentSection]?.append(entry)
            }
        }
        BatteryTests.pathAdvice(this).forEach { container.addView(makeRow("Finding", it)) }
        container.addView(buildBatteryButtons())

        // Basics (same rows as before)
        container.addView(makeSectionSubHeader("Basics"))
        container.addView(makeRow("Level", "${batteryPct}%"))
        container.addView(makeRow("Status", batteryStatus))
        container.addView(makeRow("Health", batteryHealth))
        container.addView(makeRow("Technology", batteryTech))
        container.addView(makeRow("Temperature", batteryTemp))
        container.addView(makeRow("Voltage", batteryVoltage))
        container.addView(makeRow("Power Source", r.plugLabel))

        // Capacity and wear
        container.addView(makeSectionSubHeader("Capacity and Wear"))
        container.addView(makeRow("Cycle Count", r.cycleCount?.toString() ?: "Not reported"))
        container.addView(makeRow("Charge Counter", r.chargeCounterMah?.let { BatteryDiagnostics.fmtMah(it) } ?: "Not reported"))
        container.addView(makeRow("Est. Full Capacity", r.estimatedFullMah?.let { "${BatteryDiagnostics.fmtMah(it)} (${r.capacitySource.lowercase()})" } ?: "Not available"))
        val ratedText = when {
            savedMah != null -> "${BatteryDiagnostics.fmtMah(savedMah.toDouble())}  (tap to change)"
            configuredMah != null -> "${BatteryDiagnostics.fmtMah(configuredMah.toDouble())} from the phone  (tap to override)"
            else -> "Not set (tap to enter)"
        }
        val ratedRow = makeRow("Rated Capacity", ratedText)
        (ratedRow.getChildAt(1) as TextView).setTextColor(Color.parseColor("#00AAFF"))
        ratedRow.setOnClickListener { showRatedCapacityDialog(savedMah) }
        container.addView(ratedRow)
        container.addView(makeRow("Capacity vs Rated", r.capacityPct?.let { "$it%" + if (r.capacityUnconfirmed) " (unconfirmed)" else if (r.capacityCorrected) " (corrected)" else "" } ?: "Needs rated capacity"))
        val historyText = if (h.estimate != null) {
            "${h.snapshotCount} saved, capacity fit active"
        } else {
            "${h.snapshotCount} saved (${h.usablePoints} of ${BatteryHistory.MIN_POINTS_FOR_FIT} usable, ${h.usableSpread}% of ${BatteryHistory.MIN_SPREAD_FOR_FIT}% charge spread)"
        }
        container.addView(makeRow("History Readings", historyText))
        container.addView(makeRow("Wear Trend", r.wearTrend ?: "Needs a capacity estimate"))
        container.addView(makeRow("Energy Remaining", r.energyWh?.let { wh ->
            "%.2f Wh".format(java.util.Locale.US, wh) + (r.impliedVolts?.let { v -> " (implies %.2f V)".format(java.util.Locale.US, v) } ?: "")
        } ?: "Not reported"))
        container.addView(makeRow("Counter Check", r.counterCheckText ?: "Not available"))

        // Drain and charging
        container.addView(makeSectionSubHeader("Drain and Charging"))
        container.addView(makeRow(if (isPlugged) "Charge Current" else "Current Draw", r.currentMa?.let { BatteryDiagnostics.fmtMa(it) } ?: "Not reported"))
        if (r.watts != null) container.addView(makeRow("Power", BatteryDiagnostics.fmtW(r.watts)))
        if (!isPlugged) {
            container.addView(makeRow("Time Left at This Draw", r.hoursLeft?.let { "%.1f hours".format(java.util.Locale.US, it) } ?: "Not available"))
            container.addView(makeRow("Drain Check", when {
                r.currentMa == null -> "Not available"
                r.heavyDrain -> "⚠️ High right now (screen on)"
                else -> "✅ Normal"
            }))
        } else {
            container.addView(makeRow("Charge Speed", when {
                r.drainingWhilePlugged -> "⚠️ Losing charge"
                batteryPct >= 99 -> "✅ Full"
                !r.isCharging -> "⚠️ Plugged in but not charging"
                r.currentMa == null -> "Not available"
                r.slowCharge -> "⚠️ Slow"
                else -> "✅ OK"
            }))
        }
        val quiet = h.quietest
        container.addView(makeRow("Idle Drain", if (quiet != null) {
            "%.1f%% per hour (lost %d%% over %.1f h)".format(java.util.Locale.US, quiet.ratePerHour, quiet.dropPct, quiet.hours)
        } else "Needs a few hours between launches"))
    }

    private fun makeBatteryButton(label: String, bg: String, onClick: () -> Unit, marginStart: Int, marginEnd: Int) = Button(this).apply {
        text = label; textSize = 12f; setTextColor(Color.parseColor("#1A1A1A")); setBackgroundColor(Color.parseColor(bg))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(marginStart, 0, marginEnd, 0) }
        setOnClickListener { onClick() }
    }

    private fun buildBatteryButtons(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 12, 0, 12) }
        }
        row.addView(makeBatteryButton("🔌 Charging Test", "#00FF88", {
            activeTest?.cancel()
            val t = BatteryTests.ChargingTestRunner(this) { activeTest = null; rebuildKeepingScroll() }
            activeTest = t
            t.start()
        }, 0, 4))
        row.addView(makeBatteryButton("📉 Stress Test", "#00AAFF", {
            activeTest?.cancel()
            val t = BatteryTests.StressTestRunner(this) { activeTest = null; rebuildKeepingScroll() }
            activeTest = t
            t.start()
        }, 4, 0))
        return row
    }

    private fun showRatedCapacityDialog(current: Int?) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "e.g. 5000"
            if (current != null) { setText(current.toString()); setSelection(text.length) }
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Rated battery capacity")
            .setMessage("Enter the capacity from your phone's spec sheet or battery label, in mAh.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val value = input.text.toString().trim().toIntOrNull()
                if (value == null || value < BatteryDiagnostics.MIN_RATED_MAH || value > BatteryDiagnostics.MAX_RATED_MAH) {
                    Toast.makeText(this, "Enter a number from ${BatteryDiagnostics.MIN_RATED_MAH} to ${BatteryDiagnostics.MAX_RATED_MAH}", Toast.LENGTH_LONG).show()
                } else {
                    BatteryDiagnostics.setRatedMah(this, value)
                    rebuildKeepingScroll()
                }
            }
            .setNeutralButton("Clear") { _, _ ->
                BatteryDiagnostics.setRatedMah(this, null)
                rebuildKeepingScroll()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun rebuildKeepingScroll() {
        val data = lastData ?: return
        pendingScrollY = scrollRef?.scrollY ?: 0
        buildUI(data)
    }

    private fun addDiag(container: LinearLayout, icon: String, label: String, advice: String) {
        diagShareText.append("$icon $label: $advice\n")
        container.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(0, 8, 0, 8)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(this@MainActivity).apply { text = icon; textSize = 14f; setPadding(0, 0, 12, 0) })
                addView(TextView(this@MainActivity).apply {
                    text = label; textSize = 13f; setTextColor(Color.WHITE)
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                })
            })
            addView(TextView(this@MainActivity).apply {
                text = advice; textSize = 12f; setTextColor(Color.parseColor("#AAAAAA")); setPadding(26, 2, 0, 0)
            })
        })
    }

    // ─────────────────────────────────────────────────────────────────────
    // GPU / OpenGL
    // ─────────────────────────────────────────────────────────────────────

    private fun getGpuInfo(): Pair<String, String> {
        return try {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            EGL14.eglInitialize(display, null, 0, null, 0)
            val attribs = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1); val numConfigs = IntArray(1)
            EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0)
            val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            val surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            EGL14.eglMakeCurrent(display, surface, surface, context)
            val vendor = GLES20.glGetString(GLES20.GL_VENDOR) ?: "Unknown"
            val renderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "Unknown"
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface); EGL14.eglDestroyContext(display, context)
            Pair(vendor, renderer)
        } catch (e: Exception) { Pair("Unknown", "Unknown") }
    }

    private fun getOpenGlVersion(): String {
        return try {
            val actMgr = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val configInfo = actMgr.deviceConfigurationInfo
            val glEsVersion = configInfo.reqGlEsVersion
            "OpenGL ES ${(glEsVersion and 0xffff0000.toInt()) shr 16}.${glEsVersion and 0x0000ffff}"
        } catch (e: Exception) { "Unknown" }
    }

    // ─────────────────────────────────────────────────────────────────────
    // SHARE
    // ─────────────────────────────────────────────────────────────────────

    private fun shareSpecs() {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, shareText.toString())
            putExtra(Intent.EXTRA_SUBJECT, "My Phone Specs — PhoneCheck by Sashy Studios")
        }, "Share your phone specs"))
    }

    private fun shareDiag() {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, diagShareText.toString())
            putExtra(Intent.EXTRA_SUBJECT, "My Phone Diagnostics — PhoneCheck by Sashy Studios")
        }, "Share your diagnostics"))
    }

    // ─────────────────────────────────────────────────────────────────────
    // UI HELPERS
    // ─────────────────────────────────────────────────────────────────────

    private fun makeTitle(text: String) = TextView(this).apply {
        this.text = text; textSize = 28f; setTextColor(Color.parseColor("#00FF88"))
        typeface = android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.BOLD); setPadding(0, 0, 0, 4)
    }

    private fun makeSubtitle(text: String) = TextView(this).apply {
        this.text = text; textSize = 13f; setTextColor(Color.parseColor("#666666")); setPadding(0, 0, 0, 24)
    }

    private fun makeSectionHeader(text: String): LinearLayout {
        val sectionKey = text.replace(Regex("[^A-Za-z]"), "")
        sectionTexts[sectionKey] = StringBuilder(); sectionTexts[sectionKey]?.append("── $text ──\n"); currentSection = sectionKey
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, 24, 0, 12); gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply {
                this.text = text; textSize = 16f; setTextColor(Color.parseColor("#00FF88"))
                typeface = android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(this@MainActivity).apply {
                this.text = "📤"; textSize = 16f; setPadding(16, 0, 0, 0)
                setOnClickListener {
                    val sectionContent = sectionTexts[sectionKey]?.toString() ?: ""
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, "📱 PhoneCheck by Sashy Studios\nsashystudios.com\n\n$sectionContent")
                        putExtra(Intent.EXTRA_SUBJECT, "$text — PhoneCheck by Sashy Studios")
                    }, "Share $text"))
                }
            })
        }
    }

    private fun makeSectionSubHeader(text: String) = TextView(this).apply {
        this.text = text; textSize = 13f; setTextColor(Color.parseColor("#00CC66"))
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL); setPadding(0, 16, 0, 6)
    }

    private fun makeDiagHeader(text: String) = TextView(this).apply {
        this.text = text; textSize = 14f; setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL); setPadding(0, 20, 0, 8)
    }

    private fun makeRow(label: String, value: String, includeInShare: Boolean = true, shareValue: String = value): LinearLayout {
        if (includeInShare) {
            shareText.append("$label: $shareValue\n")
            if (currentSection.isNotEmpty()) sectionTexts[currentSection]?.append("$label: $shareValue\n")
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, 6, 0, 6)
            addView(TextView(this@MainActivity).apply {
                text = label; textSize = 12f; setTextColor(Color.parseColor("#999999"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(this@MainActivity).apply {
                this.text = value; textSize = 12f; setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.8f)
            })
        }
    }

    private fun makeDivider() = TextView(this).apply {
        text = ""; setPadding(0, 8, 0, 8); setBackgroundColor(Color.parseColor("#333333"))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply { setMargins(0, 16, 0, 8) }
    }

    private fun makeFooter(text: String) = TextView(this).apply {
        this.text = text; textSize = 11f; setTextColor(Color.parseColor("#444444")); setPadding(0, 32, 0, 32)
        gravity = android.view.Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    private val showSeekShotCallout = false

    private fun makeSeekShotCallout(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#0D1F0D")); setStroke(1, Color.parseColor("#00FF88")); cornerRadius = 24f
            }
            addView(TextView(this@MainActivity).apply {
                text = "📷  Unlock Your Camera Hardware"; textSize = 16f; setTextColor(Color.parseColor("#00FF88"))
                typeface = android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.BOLD); setPadding(0, 0, 0, 12)
            })
            addView(TextView(this@MainActivity).apply {
                text = "PhoneCheck just showed you what your phone is capable of. SeekShot unlocks 100% of your camera hardware — every lens, every megapixel, every frame rate your device can physically shoot."
                textSize = 13f; setTextColor(Color.parseColor("#CCCCCC")); setPadding(0, 0, 0, 20)
            })
            addView(Button(this@MainActivity).apply {
                text = "Learn More — SeekShot  →"; textSize = 13f; setTextColor(Color.parseColor("#1A1A1A")); setBackgroundColor(Color.parseColor("#00FF88"))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                setOnClickListener {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://sashystudios.com/#seekshot")))
                }
            })
        }
    }
}