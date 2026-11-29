package com.example.stepspoofer

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class StepHook : IXposedHookLoadPackage {

    private val jitterMs = 45L
    private val handler = Handler(Looper.getMainLooper())
    private val activeTasks = ConcurrentHashMap<SensorEventListener, Runnable>()

    private val prefs by lazy {
        XSharedPreferences("com.example.stepspoofer", "step_prefs")
    }

    @Volatile private var totalSteps = 1000f
    @Volatile private var lastStepTimeMs = SystemClock.elapsedRealtime()
    @Volatile private var currentStepIntervalMs = 60_000L / 165L
    @Volatile private var isSpoofingActive = false

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val sensorManagerClass = XposedHelpers.findClassIfExists(
            "android.hardware.SystemSensorManager",
            lpparam.classLoader
        ) ?: return

        val eventQueueClass = XposedHelpers.findClassIfExists(
            "android.hardware.SystemSensorManager\$SensorEventQueue",
            lpparam.classLoader
        ) ?: return

        XposedBridge.hookAllMethods(
            sensorManagerClass,
            "registerListenerImpl",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val listener = param.args[0] as? SensorEventListener ?: return
                    val sensor = param.args[1] as? Sensor ?: return

                    if (sensor.type == Sensor.TYPE_STEP_COUNTER || sensor.type == Sensor.TYPE_STEP_DETECTOR) {
                        startSpoofing(listener, sensor)
                    }
                }
            }
        )

        XposedBridge.hookAllMethods(
            sensorManagerClass,
            "unregisterListenerImpl",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val listener = param.args[0] as? SensorEventListener ?: return
                    stopSpoofing(listener)
                }
            }
        )

        XposedBridge.hookAllMethods(
            eventQueueClass,
            "dispatchSensorEvent",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isSpoofingActive) return

                    val handle = param.args[0] as? Int ?: return
                    val values = param.args[1] as? FloatArray ?: return
                    val sensor = getSensorByHandle(param.thisObject, handle) ?: return

                    when (sensor.type) {
                        Sensor.TYPE_ACCELEROMETER -> fillRunningAccelValues(values)
                        Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR -> param.result = null
                    }
                }
            }
        )
    }

    private fun startSpoofing(listener: SensorEventListener, sensor: Sensor) {
        stopSpoofing(listener)

        val task = object : Runnable {
            override fun run() {
                prefs.reload()
                val enabled = prefs.getBoolean("enabled", true)
                val targetCadence = prefs.getInt("cadence", 165).coerceIn(100, 240)

                if (!enabled) {
                    isSpoofingActive = false
                    handler.postDelayed(this, 1000L)
                    return
                }

                isSpoofingActive = true
                val baseIntervalMs = 60_000L / targetCadence.toLong()
                val now = SystemClock.elapsedRealtime()
                val nextDelay = (baseIntervalMs + Random.nextLong(-jitterMs, jitterMs + 1)).coerceAtLeast(200L)

                lastStepTimeMs = now
                currentStepIntervalMs = nextDelay

                val event = createSensorEvent(sensor)
                if (event != null) {
                    if (sensor.type == Sensor.TYPE_STEP_COUNTER) {
                        totalSteps += 1f
                        event.values[0] = totalSteps
                    } else {
                        event.values[0] = 1.0f
                    }
                    try {
                        listener.onSensorChanged(event)
                    } catch (_: Throwable) {
                        stopSpoofing(listener)
                        return
                    }
                }
                handler.postDelayed(this, nextDelay)
            }
        }

        activeTasks[listener] = task
        handler.post(task)
    }

    private fun stopSpoofing(listener: SensorEventListener) {
        activeTasks.remove(listener)?.let { handler.removeCallbacks(it) }
        if (activeTasks.isEmpty()) {
            isSpoofingActive = false
        }
    }

    private fun fillRunningAccelValues(values: FloatArray) {
        val now = SystemClock.elapsedRealtime()
        val elapsed = (now - lastStepTimeMs).coerceAtLeast(0L)
        val progress = (elapsed.toDouble() / currentStepIntervalMs.toDouble()).coerceIn(0.0, 1.0)
        val phase = progress * 2.0 * PI
        val footSign = if (totalSteps.toInt() % 2 == 0) 1.0 else -1.0

        val noiseX = (Random.nextDouble() - 0.5) * 0.6
        val noiseY = (Random.nextDouble() - 0.5) * 0.8
        val noiseZ = (Random.nextDouble() - 0.5) * 0.6

        values[0] = (1.4 * footSign * sin(phase * 0.5) + noiseX).toFloat()
        values[1] = (9.81 + 4.8 * sin(phase) + 1.6 * sin(2.0 * phase - 0.5) + noiseY).toFloat()
        values[2] = (1.8 * sin(phase + PI / 4.0) + noiseZ).toFloat()
    }

    @Suppress("UNCHECKED_CAST")
    private fun getSensorByHandle(eventQueueObj: Any, handle: Int): Sensor? {
        return try {
            val manager = XposedHelpers.getObjectField(eventQueueObj, "mManager") ?: return null
            val handleMap = XposedHelpers.getObjectField(manager, "mHandleToSensor") as? HashMap<Int, Sensor>
            handleMap?.get(handle)
        } catch (_: Throwable) {
            null
        }
    }

    private fun createSensorEvent(sensor: Sensor): SensorEvent? {
        return try {
            val constructor = SensorEvent::class.java.getDeclaredConstructor(Int::class.java)
            constructor.isAccessible = true
            val event = constructor.newInstance(1)
            event.sensor = sensor
            event.accuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH
            event.timestamp = SystemClock.elapsedRealtimeNanos()
            event
        } catch (e: Throwable) {
            XposedBridge.log("StepHook: 创建 SensorEvent 失败: ${e.message}")
            null
        }
    }
}
