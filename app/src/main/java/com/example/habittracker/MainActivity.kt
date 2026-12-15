package com.example.habittracker

import android.Manifest
import android.app.DatePickerDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.work.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

// ============================================================
// ЦВЕТА И КАТЕГОРИИ
// ============================================================
val HABIT_COLORS: List<Int> = listOf(
    0xFF4CAF50.toInt(), 0xFF2196F3.toInt(), 0xFFFF9800.toInt(), 0xFFE91E63.toInt(),
    0xFF9C27B0.toInt(), 0xFF00BCD4.toInt(), 0xFFFF5722.toInt(), 0xFF795548.toInt()
)
val CATEGORIES = listOf("Без категории", "Работа", "Финансы", "Здоровье", "Дом", "Другое")
fun habitColor(c: Int) = Color(c)

enum class SortMode { DEFAULT, ALPHA, UNDONE_FIRST, COLOR }
enum class FilterMode { ALL, DONE, UNDONE }

// ============================================================
// МОДЕЛЬ
// ============================================================
data class Habit(
    val id: String,
    val name: String,
    val description: String = "",
    val category: String = "Без категории",
    val goalPerYear: Int = 0,
    val reminderDays: List<Int> = emptyList(), // несколько дней в месяце
    val reminderHour: Int = 9,
    val warnDaysBeforeEnd: Int = 0, // напомнить за N дней до конца месяца
    val colorValue: Int = 0xFF4CAF50.toInt(),
    val comments: Map<String, String> = emptyMap(),
    // Фото: "yyyy-MM" -> список путей к файлам
    val photos: Map<String, List<String>> = emptyMap(),
    // Пропущенные месяцы: "yyyy-MM" -> причина (может быть пустой)
    val skippedMonths: Map<String, String> = emptyMap(),
    val createdAt: Long = System.currentTimeMillis()
) {
    fun completedDateIn(y: Int, m: Int): LocalDate? =
        comments.keys.map { LocalDate.parse(it) }.firstOrNull { it.year == y && it.monthValue == m }

    fun isDoneIn(y: Int, m: Int) = completedDateIn(y, m) != null
    fun isSkippedIn(y: Int, m: Int) = skippedMonths.containsKey(String.format("%04d-%02d", y, m))
    fun commentFor(d: LocalDate) = comments[d.toString()] ?: ""
    fun monthsDoneInYear(y: Int) = (1..12).count { isDoneIn(y, it) }

    fun photosForMonth(y: Int, m: Int): List<String> =
        photos[String.format("%04d-%02d", y, m)] ?: emptyList()
}

// ============================================================
// НАСТРОЙКИ
// ============================================================
enum class ThemeMode { LIGHT, DARK, SYSTEM }

class SettingsRepo(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun loadTheme(): ThemeMode {
        val s = p.getString("theme", "LIGHT") ?: "LIGHT"
        return try { ThemeMode.valueOf(s) } catch (e: Exception) { ThemeMode.LIGHT }
    }
    fun saveTheme(m: ThemeMode) { p.edit().putString("theme", m.name).apply() }

    fun isSundayFirst(): Boolean = p.getBoolean("sundayFirst", false)
    fun setSundayFirst(v: Boolean) { p.edit().putBoolean("sundayFirst", v).apply() }
}

// ============================================================
// РЕПОЗИТОРИЙ
// ============================================================
class HabitRepository(context: Context) {
    private val p = context.getSharedPreferences("habits", Context.MODE_PRIVATE)
    private val trashPrefs = context.getSharedPreferences("trash", Context.MODE_PRIVATE)

    fun loadHabits(): List<Habit> {
        val raw = p.getString("data", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return List(arr.length()) { i -> parseHabit(arr.getJSONObject(i)) }
    }

    fun saveHabits(habits: List<Habit>) {
        val arr = JSONArray()
        habits.forEach { arr.put(habitToJson(it)) }
        p.edit().putString("data", arr.toString()).apply()
    }

    fun loadTrash(): List<Habit> {
        val raw = trashPrefs.getString("data", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return List(arr.length()) { i -> parseHabit(arr.getJSONObject(i)) }
    }

    fun saveTrash(habits: List<Habit>) {
        val arr = JSONArray()
        habits.forEach { arr.put(habitToJson(it)) }
        trashPrefs.edit().putString("data", arr.toString()).apply()
    }

    private fun parseHabit(o: JSONObject): Habit {
        val commentsObj = o.optJSONObject("comments") ?: JSONObject()
        val comments = mutableMapOf<String, String>()
        commentsObj.keys().forEach { k -> comments[k] = commentsObj.getString(k) }

        val photosObj = o.optJSONObject("photos") ?: JSONObject()
        val photos = mutableMapOf<String, List<String>>()
        photosObj.keys().forEach { k ->
            val arr = photosObj.getJSONArray(k)
            val list = List(arr.length()) { j -> arr.getString(j) }
            photos[k] = list
        }

        val skippedObj = o.optJSONObject("skipped") ?: JSONObject()
        val skipped = mutableMapOf<String, String>()
        skippedObj.keys().forEach { k -> skipped[k] = skippedObj.getString(k) }

        val remArr = o.optJSONArray("reminderDays")
        val reminderDays = if (remArr != null) List(remArr.length()) { j -> remArr.getInt(j) } else emptyList()

        return Habit(
            id = o.getString("id"),
            name = o.getString("name"),
            description = o.optString("desc", ""),
            category = o.optString("cat", "Без категории"),
            goalPerYear = o.optInt("goal", 0),
            reminderDays = reminderDays,
            reminderHour = o.optInt("reminderHour", 9),
            warnDaysBeforeEnd = o.optInt("warnDays", 0),
            colorValue = o.optInt("color", 0xFF4CAF50.toInt()),
            comments = comments,
            photos = photos,
            skippedMonths = skipped,
            createdAt = o.optLong("createdAt", System.currentTimeMillis())
        )
    }

    private fun habitToJson(h: Habit): JSONObject {
        val o = JSONObject()
        o.put("id", h.id)
        o.put("name", h.name)
        o.put("desc", h.description)
        o.put("cat", h.category)
        o.put("goal", h.goalPerYear)
        o.put("reminderHour", h.reminderHour)
        o.put("warnDays", h.warnDaysBeforeEnd)
        o.put("color", h.colorValue)
        o.put("createdAt", h.createdAt)

        val rd = JSONArray()
        h.reminderDays.forEach { rd.put(it) }
        o.put("reminderDays", rd)

        val co = JSONObject()
        h.comments.forEach { (k, v) -> co.put(k, v) }
        o.put("comments", co)

        val ph = JSONObject()
        h.photos.forEach { (month, list) ->
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            ph.put(month, arr)
        }
        o.put("photos", ph)

        val sk = JSONObject()
        h.skippedMonths.forEach { (k, v) -> sk.put(k, v) }
        o.put("skipped", sk)

        return o
    }
}

// ============================================================
// VIEWMODEL
// ============================================================
class HabitViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val repo = HabitRepository(app)
    private val settings = SettingsRepo(app)

    val habits = mutableStateOf<List<Habit>>(emptyList())
    val trash = mutableStateOf<List<Habit>>(emptyList())
    val viewYear = mutableStateOf(LocalDate.now().year)
    val viewMonth = mutableStateOf(LocalDate.now().monthValue)
    val themeMode = mutableStateOf(settings.loadTheme())
    val sundayFirst = mutableStateOf(settings.isSundayFirst())

    val searchQuery = mutableStateOf("")
    val filterMode = mutableStateOf(FilterMode.ALL)
    val sortMode = mutableStateOf(SortMode.DEFAULT)
    val filterCategory = mutableStateOf("Все")

    init {
        habits.value = repo.loadHabits()
        trash.value = repo.loadTrash()
        rescheduleAllReminders()
    }

    fun setTheme(m: ThemeMode) { themeMode.value = m; settings.saveTheme(m) }
    fun setSundayFirst(v: Boolean) { sundayFirst.value = v; settings.setSundayFirst(v) }

    fun addHabit(name: String, desc: String, cat: String, goal: Int,
                 remDays: List<Int>, remHour: Int, warn: Int, colorValue: Int) {
        if (name.isBlank()) return
        val h = Habit(
            id = UUID.randomUUID().toString(), name = name.trim(),
            description = desc.trim(), category = cat,
            goalPerYear = goal.coerceIn(0, 12),
            reminderDays = remDays.filter { it in 1..28 }.distinct().sorted(),
            reminderHour = remHour.coerceIn(0, 23),
            warnDaysBeforeEnd = warn.coerceIn(0, 15),
            colorValue = colorValue
        )
        habits.value = habits.value + h
        persist(); rescheduleAllReminders(); updateWidget()
    }

    fun updateHabit(h: Habit) {
        habits.value = habits.value.map { if (it.id == h.id) h else it }
        persist(); rescheduleAllReminders(); updateWidget()
    }

    fun deleteHabit(id: String) {
        val h = habits.value.firstOrNull { it.id == id } ?: return
        habits.value = habits.value.filter { it.id != id }
        trash.value = trash.value + h
        persist(); repo.saveTrash(trash.value)
        ReminderScheduler.cancel(getApplication(), id)
        updateWidget()
    }

    fun restoreFromTrash(id: String) {
        val h = trash.value.firstOrNull { it.id == id } ?: return
        trash.value = trash.value.filter { it.id != id }
        habits.value = habits.value + h
        persist(); repo.saveTrash(trash.value)
        rescheduleAllReminders(); updateWidget()
    }

    fun deleteForever(id: String) {
        val h = trash.value.firstOrNull { it.id == id } ?: return
        h.photos.values.flatten().forEach { File(it).delete() }
        trash.value = trash.value.filter { it.id != id }
        repo.saveTrash(trash.value)
    }

    fun toggleDate(habitId: String, date: LocalDate, comment: String = "") {
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            val d = date.toString(); val same = h.comments.containsKey(d)
            val other = h.comments.filterKeys { s ->
                val ld = LocalDate.parse(s)
                !(ld.year == date.year && ld.monthValue == date.monthValue)
            }.toMutableMap()
            h.copy(comments = if (same) other else other.apply { put(d, comment) })
        }
        persist(); updateWidget()
    }

    fun removeDate(habitId: String, date: LocalDate) {
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            h.copy(comments = h.comments - date.toString())
        }
        persist(); updateWidget()
    }

    fun skipMonth(habitId: String, year: Int, month: Int, reason: String = "") {
        val key = String.format("%04d-%02d", year, month)
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            // Снимаем отметку, если была
            val newComments = h.comments.filterKeys { s ->
                val ld = LocalDate.parse(s)
                !(ld.year == year && ld.monthValue == month)
            }
            h.copy(comments = newComments, skippedMonths = h.skippedMonths + (key to reason))
        }
        persist(); updateWidget()
    }

    fun unskipMonth(habitId: String, year: Int, month: Int) {
        val key = String.format("%04d-%02d", year, month)
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            h.copy(skippedMonths = h.skippedMonths - key)
        }
        persist()
    }

    fun addPhoto(habitId: String, year: Int, month: Int, path: String) {
        val key = String.format("%04d-%02d", year, month)
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            val cur = h.photos[key] ?: emptyList()
            h.copy(photos = h.photos + (key to (cur + path)))
        }
        persist()
    }

    fun removePhoto(habitId: String, year: Int, month: Int, path: String) {
        val key = String.format("%04d-%02d", year, month)
        File(path).delete()
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            val cur = (h.photos[key] ?: emptyList()).filter { it != path }
            if (cur.isEmpty()) h.copy(photos = h.photos - key)
            else h.copy(photos = h.photos + (key to cur))
        }
        persist()
    }

    fun prevMonth() {
        var y = viewYear.value; var m = viewMonth.value - 1
        if (m < 1) { m = 12; y-- }
        viewYear.value = y; viewMonth.value = m
    }

    fun nextMonth() {
        var y = viewYear.value; var m = viewMonth.value + 1
        if (m > 12) { m = 1; y++ }
        viewYear.value = y; viewMonth.value = m
    }

    fun visibleHabits(): List<Habit> {
        val y = viewYear.value; val m = viewMonth.value
        val q = searchQuery.value.trim().lowercase()
        var list = habits.value.filter { h ->
            val matchesQ = q.isEmpty() || h.name.lowercase().contains(q) ||
                    h.description.lowercase().contains(q) ||
                    h.commentFor(LocalDate.now()).lowercase().contains(q)
            val matchesF = when (filterMode.value) {
                FilterMode.ALL -> true
                FilterMode.DONE -> h.isDoneIn(y, m)
                FilterMode.UNDONE -> !h.isDoneIn(y, m) && !h.isSkippedIn(y, m)
            }
            val matchesC = filterCategory.value == "Все" || h.category == filterCategory.value
            matchesQ && matchesF && matchesC
        }
        list = when (sortMode.value) {
            SortMode.DEFAULT -> list
            SortMode.ALPHA -> list.sortedBy { it.name.lowercase() }
            SortMode.UNDONE_FIRST -> list.sortedBy { if (it.isDoneIn(y, m)) 1 else 0 }
            SortMode.COLOR -> list.sortedBy { it.colorValue }
        }
        return list
    }

    fun exportCsv(): String {
        val sb = StringBuilder("Задача;Категория;Год;Месяц;День;Комментарий\n")
        habits.value.forEach { h ->
            h.comments.entries.sortedBy { it.key }.forEach { (ds, c) ->
                val ld = LocalDate.parse(ds)
                sb.append("${esc(h.name)};${esc(h.category)};${ld.year};${ld.monthValue};${ld.dayOfMonth};${esc(c)}\n")
            }
        }
        return sb.toString()
    }

    /** Экспорт JSON-бэкапа (с фото в Base64) */
    fun exportJson(): String {
        val root = JSONObject()
        root.put("version", 2)
        root.put("exportedAt", System.currentTimeMillis())
        val arr = JSONArray()
        habits.value.forEach { h ->
            val o = JSONObject()
            o.put("id", h.id); o.put("name", h.name)
            o.put("desc", h.description); o.put("cat", h.category)
            o.put("goal", h.goalPerYear); o.put("reminderHour", h.reminderHour)
            o.put("warnDays", h.warnDaysBeforeEnd); o.put("color", h.colorValue)
            o.put("createdAt", h.createdAt)
            val rd = JSONArray(); h.reminderDays.forEach { rd.put(it) }
            o.put("reminderDays", rd)
            val co = JSONObject(); h.comments.forEach { (k, v) -> co.put(k, v) }
            o.put("comments", co)
            val sk = JSONObject(); h.skippedMonths.forEach { (k, v) -> sk.put(k, v) }
            o.put("skipped", sk)
            val ph = JSONObject()
            h.photos.forEach { (month, list) ->
                val arrB64 = JSONArray()
                list.forEach { path ->
                    try {
                        val bytes = File(path).readBytes()
                        arrB64.put(Base64.encodeToString(bytes, Base64.NO_WRAP))
                    } catch (e: Exception) {}
                }
                ph.put(month, arrB64)
            }
            o.put("photos", ph)
            arr.put(o)
        }
        root.put("habits", arr)
        return root.toString(2)
    }

    /** Импорт JSON-бэкапа. Возвращает количество загруженных задач или -1 при ошибке */
    fun importJson(json: String): Int {
        return try {
            val root = JSONObject(json)
            val arr = root.getJSONArray("habits")
            val newHabits = mutableListOf<Habit>()
            val photoDir = File(getApplication<android.app.Application>().filesDir, "photos")
            if (!photoDir.exists()) photoDir.mkdirs()

            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val commentsObj = o.optJSONObject("comments") ?: JSONObject()
                val comments = mutableMapOf<String, String>()
                commentsObj.keys().forEach { k -> comments[k] = commentsObj.getString(k) }

                val skippedObj = o.optJSONObject("skipped") ?: JSONObject()
                val skipped = mutableMapOf<String, String>()
                skippedObj.keys().forEach { k -> skipped[k] = skippedObj.getString(k) }

                val remArr = o.optJSONArray("reminderDays")
                val remDays = if (remArr != null) List(remArr.length()) { j -> remArr.getInt(j) } else emptyList()

                val photosObj = o.optJSONObject("photos") ?: JSONObject()
                val photos = mutableMapOf<String, List<String>>()
                photosObj.keys().forEach { month ->
                    val arrB64 = photosObj.getJSONArray(month)
                    val paths = mutableListOf<String>()
                    for (j in 0 until arrB64.length()) {
                        val b64 = arrB64.getString(j)
                        val bytes = Base64.decode(b64, Base64.NO_WRAP)
                        val f = File(photoDir, "imp_${System.currentTimeMillis()}_${i}_$j.jpg")
                        f.writeBytes(bytes)
                        paths.add(f.absolutePath)
                    }
                    photos[month] = paths
                }

                newHabits.add(Habit(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    name = o.getString("name"),
                    description = o.optString("desc", ""),
                    category = o.optString("cat", "Без категории"),
                    goalPerYear = o.optInt("goal", 0),
                    reminderDays = remDays,
                    reminderHour = o.optInt("reminderHour", 9),
                    warnDaysBeforeEnd = o.optInt("warnDays", 0),
                    colorValue = o.optInt("color", 0xFF4CAF50.toInt()),
                    comments = comments, photos = photos,
                    skippedMonths = skipped,
                    createdAt = o.optLong("createdAt", System.currentTimeMillis())
                ))
            }
            // Добавляем к существующим (или можно заменить)
            habits.value = habits.value + newHabits
            persist(); rescheduleAllReminders(); updateWidget()
            newHabits.size
        } catch (e: Exception) {
            -1
        }
    }

    /** Генерация PDF годовой сводки. Возвращает файл или null */
    fun exportPdf(year: Int): File? {
        return try {
            val doc = PdfDocument()
            val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
            val page = doc.startPage(pageInfo)
            val canvas = page.canvas
            val paint = Paint().apply { textSize = 14f; color = android.graphics.Color.BLACK }
            val bold = Paint().apply { textSize = 18f; color = android.graphics.Color.BLACK; isFakeBoldText = true }
            val small = Paint().apply { textSize = 11f; color = android.graphics.Color.DKGRAY }

            canvas.drawText("Сводка за $year год", 40f, 50f, bold)

            var y = 90f
            val months = listOf("Янв","Фев","Мар","Апр","Май","Июн","Июл","Авг","Сен","Окт","Ноя","Дек")
            // Шапка
            canvas.drawText("Задача", 40f, y, paint)
            months.forEachIndexed { idx, m ->
                canvas.drawText(m, 230f + idx * 28f, y, small)
            }
            canvas.drawText("Итог", 570f, y, small)
            y += 8f
            canvas.drawLine(40f, y, 575f, y, paint)
            y += 22f

            habits.value.forEach { h ->
                val name = if (h.name.length > 24) h.name.take(24) + "…" else h.name
                canvas.drawText(name, 40f, y, paint)
                (1..12).forEach { m ->
                    val done = h.isDoneIn(year, m)
                    val skipped = h.isSkippedIn(year, m)
                    val mark = when { done -> "✓"; skipped -> "—"; else -> "·" }
                    canvas.drawText(mark, 230f + (m - 1) * 28f, y, paint)
                }
                val dc = h.monthsDoneInYear(year)
                canvas.drawText("$dc/12", 570f, y, paint)
                y += 22f
                if (y > 800f) break
            }

            doc.finishPage(page)

            val dir = File(getApplication<android.app.Application>().filesDir, "backups")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "summary_$year.pdf")
            file.outputStream().use { doc.writeTo(it) }
            doc.close()
            file
        } catch (e: Exception) {
            null
        }
    }

    private fun esc(s: String) =
        if (s.contains(';') || s.contains('\n') || s.contains('"'))
            "\"${s.replace("\"", "\"\"")}\"" else s

    private fun rescheduleAllReminders() =
        habits.value.forEach { ReminderScheduler.schedule(getApplication(), it) }

    private fun updateWidget() {
        HabitWidgetProvider.updateAllWidgets(getApplication())
    }

    private fun persist() = repo.saveHabits(habits.value)
}

// ============================================================
// НАПОМИНАНИЯ
// ============================================================
object ReminderScheduler {
    fun schedule(app: android.app.Application, habit: Habit) {
        cancel(app, habit.id)
        if (habit.reminderDays.isEmpty()) return

        // Планируем на ближайший из дней
        val now = LocalDate.now()
        val candidates = mutableListOf<LocalDate>()
        habit.reminderDays.forEach { day ->
            var next = LocalDate.of(now.year, now.monthValue, day.coerceAtMost(28))
            if (!next.isAfter(now)) next = next.plusMonths(1)
            candidates.add(next)
        }
        val nextDate = candidates.minOrNull() ?: return
        val delayDays = ChronoUnit.DAYS.between(now, nextDate)
        val delay = TimeUnit.DAYS.toMillis(delayDays) +
                TimeUnit.HOURS.toMillis(habit.reminderHour.toLong())

        val data = workDataOf(
            "habit_id" to habit.id,
            "habit_name" to habit.name,
            "is_warning" to false
        )
        val req = PeriodicWorkRequestBuilder<ReminderWorker>(31, TimeUnit.DAYS)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(data)
            .addTag("habit_${habit.id}").build()

        WorkManager.getInstance(app).enqueueUniquePeriodicWork(
            "reminder_${habit.id}", ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, req
        )

        // Если включено предупреждение за N дней до конца месяца
        if (habit.warnDaysBeforeEnd > 0) {
            val lastDay = YearMonth.of(now.year, now.monthValue).lengthOfMonth()
            val warnDay = (lastDay - habit.warnDaysBeforeEnd).coerceAtLeast(1)
            var warnDate = LocalDate.of(now.year, now.monthValue, warnDay)
            if (!warnDate.isAfter(now)) warnDate = warnDate.plusMonths(1)
            val wDelay = TimeUnit.DAYS.toMillis(ChronoUnit.DAYS.between(now, warnDate)) +
                    TimeUnit.HOURS.toMillis(10)
            val wData = workDataOf(
                "habit_id" to habit.id,
                "habit_name" to habit.name,
                "is_warning" to true
            )
            val wReq = PeriodicWorkRequestBuilder<ReminderWorker>(31, TimeUnit.DAYS)
                .setInitialDelay(wDelay, TimeUnit.MILLISECONDS)
                .setInputData(wData)
                .addTag("warn_${habit.id}").build()
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                "warn_${habit.id}", ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, wReq
            )
        }
    }

    fun cancel(app: android.app.Application, habitId: String) {
        WorkManager.getInstance(app).cancelAllWorkByTag("habit_$habitId")
        WorkManager.getInstance(app).cancelAllWorkByTag("warn_$habitId")
    }
}

class ReminderWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val name = inputData.getString("habit_name") ?: "Задача"
        val id = inputData.getString("habit_id") ?: "0"
        val isWarn = inputData.getBoolean("is_warning", false)
        createChannel()
        sendNotification(name, id, isWarn)
        return Result.success()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Напоминания о задачах", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private fun sendNotification(name: String, id: String, isWarn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return
        }
        val title = if (isWarn) "Скоро конец месяца" else "Напоминание"
        val body = if (isWarn) "Задача ещё не выполнена: $name" else "Пора выполнить: $name"
        val n = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(applicationContext)
            .notify((id + if (isWarn) "_warn" else "").hashCode(), n)
    }

    companion object { const val CHANNEL_ID = "habit_reminders" }
}

// ============================================================
// ACTIVITY
// ============================================================
class MainActivity : ComponentActivity() {
    private val vm: HabitViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val mode by vm.themeMode
            val dark = when (mode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme(primary = Color(0xFF66BB6A))
                else lightColorScheme(primary = Color(0xFF4CAF50))
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val launcher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) {}
                    LaunchedEffect(Unit) {
                        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                AppRoot(vm)
            }
        }
    }
}

enum class Screen { MAIN, YEAR, ADD, SETTINGS, TRASH }

@Composable
fun AppRoot(vm: HabitViewModel) {
    var screen by remember { mutableStateOf(Screen.MAIN) }
    var editing by remember { mutableStateOf<Habit?>(null) }
    val ctx = LocalContext.current
    when (screen) {
        Screen.MAIN -> MainScreen(vm,
            onAdd = { editing = null; screen = Screen.ADD },
            onYear = { screen = Screen.YEAR },
            onSettings = { screen = Screen.SETTINGS },
            onEdit = { editing = it; screen = Screen.ADD },
            onExport = { shareText(ctx, "Экспорт задач", vm.exportCsv()) },
            onExportJson = { shareText(ctx, "Бэкап задач", vm.exportJson()) },
            onImportJson = { screen = Screen.SETTINGS }
        )
        Screen.YEAR -> YearScreen(vm) { screen = Screen.MAIN }
        Screen.SETTINGS -> SettingsScreen(vm, onBack = { screen = Screen.MAIN },
            onTrash = { screen = Screen.TRASH })
        Screen.TRASH -> TrashScreen(vm) { screen = Screen.SETTINGS }
        Screen.ADD -> AddEditScreen(editing,
            onSave = { name, desc, cat, goal, days, hr, warn, color ->
                if (editing == null) vm.addHabit(name, desc, cat, goal, days, hr, warn, color)
                else vm.updateHabit(editing!!.copy(
                    name = name, description = desc, category = cat,
                    goalPerYear = goal, reminderDays = days,
                    reminderHour = hr, warnDaysBeforeEnd = warn, colorValue = color
                ))
                screen = Screen.MAIN
            },
            onCancel = { screen = Screen.MAIN }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: HabitViewModel, onAdd: () -> Unit, onYear: () -> Unit,
               onSettings: () -> Unit, onEdit: (Habit) -> Unit,
               onExport: () -> Unit, onExportJson: () -> Unit, onImportJson: () -> Unit) {
    val habits by vm.habits
    val trash by vm.trash
    val year by vm.viewYear
    val month by vm.viewMonth
    val searchQ by vm.searchQuery
    val filter by vm.filterMode
    val sort by vm.sortMode
    val cat by vm.filterCategory
    var expandedId by remember { mutableStateOf<String?>(null) }
    var showFilters by remember { mutableStateOf(false) }

    val visible = vm.visibleHabits()
    val total = habits.size
    val done = habits.count { it.isDoneIn(year, month) }
    val pct = if (total > 0) done * 100 / total else 0
    val ctx = LocalContext.current

    // Восстановление из файла бэкапа
    val pickJson = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            try {
                val json = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                val n = vm.importJson(json)
                if (n >= 0) {
                    android.widget.Toast.makeText(ctx, "Импортировано: $n", android.widget.Toast.LENGTH_LONG).show()
                } else {
                    android.widget.Toast.makeText(ctx, "Ошибка импорта", android.widget.Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                android.widget.Toast.makeText(ctx, "Ошибка: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Трекер задач") },
                actions = {
                    IconButton(onClick = onYear) { Icon(Icons.Default.CalendarMonth, "Сводка") }
                    IconButton(onClick = onExport) { Icon(Icons.Default.Share, "Экспорт CSV") }
                    IconButton(onClick = onExportJson) { Icon(Icons.Default.Backup, "Экспорт JSON") }
                    IconButton(onClick = { pickJson.launch("*/*") }) { Icon(Icons.Default.Restore, "Импорт JSON") }
                    IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Настройки") }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAdd,
                icon = { Icon(Icons.Default.Add, null) },
                text = { Text("Задача") }
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize()) {

            // Поиск
            OutlinedTextField(
                value = searchQ,
                onValueChange = { vm.searchQuery.value = it },
                placeholder = { Text("Поиск...") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = {
                    if (searchQ.isNotEmpty()) IconButton({ vm.searchQuery.value = "" }) {
                        Icon(Icons.Default.Clear, null)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(Modifier.height(6.dp))

            // Кнопка фильтров
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = showFilters,
                    onClick = { showFilters = !showFilters },
                    label = { Text("Фильтры") },
                    leadingIcon = { Icon(Icons.Default.FilterList, null, Modifier.size(16.dp)) }
                )
                Spacer(Modifier.width(8.dp))
                if (filter != FilterMode.ALL) {
                    AssistChip(onClick = { vm.filterMode.value = FilterMode.ALL },
                        label = { Text(when (filter) {
                            FilterMode.DONE -> "Выполненные ×"
                            FilterMode.UNDONE -> "Невыполненные ×"
                            else -> ""
                        }) })
                }
                if (cat != "Все") {
                    AssistChip(onClick = { vm.filterCategory.value = "Все" },
                        label = { Text("$cat ×") })
                }
            }

            if (showFilters) {
                Spacer(Modifier.height(6.dp))
                // Фильтр по статусу
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    listOf(FilterMode.ALL to "Все", FilterMode.DONE to "Выполненные", FilterMode.UNDONE to "Невыполненные")
                        .forEach { (m, title) ->
                            FilterChip(
                                selected = filter == m,
                                onClick = { vm.filterMode.value = m },
                                label = { Text(title) },
                                modifier = Modifier.padding(end = 6.dp)
                            )
                        }
                }
                Spacer(Modifier.height(4.dp))
                // Фильтр по категории
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    (listOf("Все") + CATEGORIES).forEach { c ->
                        FilterChip(
                            selected = cat == c,
                            onClick = { vm.filterCategory.value = c },
                            label = { Text(c) },
                            modifier = Modifier.padding(end = 6.dp)
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                // Сортировка
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    listOf(SortMode.DEFAULT to "По умолчанию", SortMode.ALPHA to "А–Я",
                        SortMode.UNDONE_FIRST to "Сначала невыполненные", SortMode.COLOR to "По цвету")
                        .forEach { (s, title) ->
                            FilterChip(
                                selected = sort == s,
                                onClick = { vm.sortMode.value = s },
                                label = { Text(title) },
                                modifier = Modifier.padding(end = 6.dp)
                            )
                        }
                }
            }

            Spacer(Modifier.height(8.dp))

            // Переключатель месяца
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                IconButton(onClick = { vm.prevMonth() }) { Icon(Icons.Default.ChevronLeft, null) }
                val mn = LocalDate.of(year, month, 1).month
                    .getDisplayName(TextStyle.FULL_STANDALONE, Locale("ru"))
                Text("${mn.replaceFirstChar { it.uppercase() }} $year",
                    fontSize = 20.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = { vm.nextMonth() }) { Icon(Icons.Default.ChevronRight, null) }
            }

            // Общий прогресс
            if (total > 0) {
                Spacer(Modifier.height(6.dp))
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(12.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Text("Прогресс за месяц", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text("$done из $total ($pct%)", fontWeight = FontWeight.Bold, fontSize = 14.sp,
                                color = when { pct == 100 -> Color(0xFF4CAF50); pct >= 50 -> Color(0xFFFF9800); else -> Color(0xFFE53935) })
                        }
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { pct / 100f },
                            modifier = Modifier.fillMaxWidth().height(8.dp),
                            color = when { pct == 100 -> Color(0xFF4CAF50); pct >= 50 -> Color(0xFFFF9800); else -> Color(0xFFE53935) })
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            if (visible.isEmpty()) {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text(
                        if (habits.isEmpty()) "Нажмите «Задача», чтобы добавить"
                        else "Ничего не найдено",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(visible) { h ->
                        HabitCard(h, year, month, expandedId == h.id,
                            onToggle = { expandedId = if (expandedId == h.id) null else h.id },
                            onApply = { d, c -> vm.toggleDate(h.id, d, c) },
                            onRemove = { d -> vm.removeDate(h.id, d) },
                            onEdit = { onEdit(h) },
                            onDelete = { vm.deleteHabit(h.id) },
                            onSkip = { vm.skipMonth(h.id, year, month) },
                            onUnskip = { vm.unskipMonth(h.id, year, month) },
                            onAddPhoto = { path -> vm.addPhoto(h.id, year, month, path) },
                            onRemovePhoto = { path -> vm.removePhoto(h.id, year, month, path) },
                            sundayFirst = vm.sundayFirst.value
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun HabitCard(
    habit: Habit, year: Int, month: Int, expanded: Boolean,
    onToggle: () -> Unit, onApply: (LocalDate, String) -> Unit,
    onRemove: (LocalDate) -> Unit, onEdit: () -> Unit, onDelete: () -> Unit,
    onSkip: () -> Unit, onUnskip: () -> Unit,
    onAddPhoto: (String) -> Unit, onRemovePhoto: (String) -> Unit,
    sundayFirst: Boolean
) {
    val doneDate = habit.completedDateIn(year, month)
    val isDone = doneDate != null
    val isSkipped = habit.isSkippedIn(year, month)
    val today = LocalDate.now()
    val comment = doneDate?.let { habit.commentFor(it) } ?: ""
    val color = habitColor(habit.colorValue)
    val photos = habit.photosForMonth(year, month)

    var dialogDate by remember { mutableStateOf<LocalDate?>(null) }
    var photoViewer by remember { mutableStateOf<String?>(null) }
    var skipDialog by remember { mutableStateOf(false) }
    val ctx = LocalContext.current

    var tempPhotoPath by remember { mutableStateOf<String?>(null) }
    val takePictureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        if (success && tempPhotoPath != null) {
            onAddPhoto(tempPhotoPath!!)
        }
    }

    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp), RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(14.dp).clip(CircleShape).background(
                    when {
                        isDone -> color
                        isSkipped -> Color(0xFF9E9E9E)
                        else -> Color(0xFFE53935)
                    }
                ))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(habit.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    if (habit.description.isNotBlank())
                        Text(habit.description, fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (habit.goalPerYear > 0)
                        Text("Цель ${habit.goalPerYear} мес/год • выполнено ${habit.monthsDoneInYear(year)}",
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = onToggle) {
                    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
                }
                IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, null) }
                IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, null, tint = Color(0xFFE53935)) }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                when {
                    isDone -> "✅ Выполнено ${doneDate!!.dayOfMonth} ${monthNameGen(month)}" +
                            if (comment.isNotBlank()) " — $comment" else ""
                    isSkipped -> "⏭ Пропущено в этом месяце"
                    else -> "❌ Не выполнено в этом месяце"
                },
                fontSize = 14.sp,
                color = when {
                    isDone -> color
                    isSkipped -> Color(0xFF9E9E9E)
                    else -> Color(0xFFE53935)
                },
                fontWeight = FontWeight.Medium
            )

            // Категория
            if (habit.category != "Без категории") {
                Spacer(Modifier.height(4.dp))
                AssistChip(onClick = {}, label = { Text(habit.category, fontSize = 11.sp) })
            }

            if (expanded) {
                Spacer(Modifier.height(12.dp)); HorizontalDivider(); Spacer(Modifier.height(12.dp))
                CalendarGrid(year, month, doneDate?.dayOfMonth, today, color, sundayFirst) { day ->
                    dialogDate = LocalDate.of(year, month, day)
                }

                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))

                // Фото за месяц
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = {
                        val path = createTempPhotoFile(ctx)
                        tempPhotoPath = path
                        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", File(path))
                        takePictureLauncher.launch(uri)
                    }) {
                        Icon(Icons.Default.PhotoCamera, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (photos.isEmpty()) "Добавить фото" else "Ещё фото")
                    }
                }

                if (photos.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(photos) { path ->
                            Box(
                                Modifier.size(72.dp).clip(RoundedCornerShape(8.dp))
                                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp))
                                    .clickable { photoViewer = path }
                            ) {
                                val bmp = remember(path) {
                                    try { BitmapFactory.decodeFile(path) } catch (e: Exception) { null }
                                }
                                if (bmp != null) Image(
                                    bitmap = bmp.asImageBitmap(), contentDescription = null,
                                    modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))

                // Кнопки пропустить / отменить пропуск
                if (isSkipped) {
                    TextButton(onClick = onUnskip) { Text("↩ Вернуть месяц") }
                } else {
                    TextButton(onClick = { skipDialog = true }) {
                        Text("⏭ Пропустить месяц", color = Color(0xFF9E9E9E))
                    }
                }
            }
        }
    }

    // Диалог просмотра фото
    if (photoViewer != null) {
        val bmp = remember(photoViewer) {
            try { BitmapFactory.decodeFile(photoViewer) } catch (e: Exception) { null }
        }
        AlertDialog(
            onDismissRequest = { photoViewer = null },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        onRemovePhoto(photoViewer!!)
                        photoViewer = null
                    }) { Text("Удалить", color = Color(0xFFE53935)) }
                    TextButton(onClick = { photoViewer = null }) { Text("Закрыть") }
                }
            },
            title = { Text(habit.name, fontSize = 15.sp) },
            text = {
                if (bmp != null) Image(
                    bitmap = bmp.asImageBitmap(), contentDescription = null,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                    contentScale = ContentScale.Fit
                ) else Text("Не удалось загрузить")
            }
        )
    }

    // Диалог пропуска
    if (skipDialog) {
        AlertDialog(
            onDismissRequest = { skipDialog = false },
            title = { Text("Пропустить месяц?") },
            text = { Text("Задача не будет считаться невыполненной в этом месяце и не испортит статистику.") },
            confirmButton = {
                TextButton(onClick = { onSkip(); skipDialog = false }) { Text("Пропустить") }
            },
            dismissButton = {
                TextButton(onClick = { skipDialog = false }) { Text("Отмена") }
            }
        )
    }

    // Диалог комментария
    val d = dialogDate
    if (d != null) {
        val isThisMonth = d.year == year && d.monthValue == month
        val existing = isThisMonth && doneDate != null
        var text by remember(d) {
            mutableStateOf(if (existing && d == doneDate) habit.commentFor(d) else "")
        }
        AlertDialog(
            onDismissRequest = { dialogDate = null },
            title = { Text("Комментарий к ${d.dayOfMonth} ${monthNameGen(d.monthValue)}", fontSize = 16.sp) },
            text = {
                if (!isThisMonth) Text("Выбран день другого месяца.", fontSize = 12.sp)
                else Column {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text("Комментарий") },
                        modifier = Modifier.fillMaxWidth(), maxLines = 4
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("Например: «оплатил 5000 ₽»", fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                if (isThisMonth) TextButton(onClick = { onApply(d, text); dialogDate = null }) {
                    Text(if (existing && d == doneDate) "Сохранить" else "Отметить")
                }
            },
            dismissButton = {
                Row {
                    if (existing && d == doneDate) TextButton(onClick = { onRemove(d); dialogDate = null }) {
                        Text("Снять", color = Color(0xFFE53935))
                    }
                    TextButton(onClick = { dialogDate = null }) { Text("Отмена") }
                }
            }
        )
    }
}

fun createTempPhotoFile(ctx: Context): String {
    val dir = File(ctx.filesDir, "photos")
    if (!dir.exists()) dir.mkdirs()
    val f = File(dir, "photo_${System.currentTimeMillis()}.jpg")
    return f.absolutePath
}

fun monthNameGen(m: Int) = listOf(
    "января","февраля","марта","апреля","мая","июня",
    "июля","августа","сентября","октября","ноября","декабря"
)[m - 1]

@Composable
fun CalendarGrid(year: Int, month: Int, selectedDay: Int?, today: LocalDate,
                 habitColor: Color, sundayFirst: Boolean, onDayClick: (Int) -> Unit) {
    val ym = YearMonth.of(year, month)
    val dim = ym.lengthOfMonth()
    val firstIso = ym.atDay(1).dayOfWeek.value // 1=Пн .. 7=Вс

    // Вычисляем, сколько пустых ячеек слева
    val offset = if (sundayFirst) {
        // Вс = 7 -> 0 пустых, Пн = 1 -> 1 пустая и т.д.
        if (firstIso == 7) 0 else firstIso
    } else {
        firstIso - 1
    }

    val labels = if (sundayFirst) listOf("Вс","Пн","Вт","Ср","Чт","Пт","Сб")
    else listOf("Пн","Вт","Ср","Чт","Пт","Сб","Вс")

    val cells: List<Int?> = buildList {
        repeat(offset) { add(null) }
        for (d in 1..dim) add(d)
        while (size % 7 != 0) add(null)
    }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            labels.forEachIndexed { idx, lbl ->
                val isWeekend = (sundayFirst && (idx == 0 || idx == 6)) || (!sundayFirst && idx >= 5)
                Text(lbl, Modifier.weight(1f), textAlign = TextAlign.Center, fontSize = 12.sp,
                    color = if (isWeekend) Color(0xFFE53935) else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium)
            }
        }
        Spacer(Modifier.height(6.dp))
        cells.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEachIndexed { idx, day ->
                    val isWeekend = (sundayFirst && (idx == 0 || idx == 6)) || (!sundayFirst && idx >= 5)
                    Box(Modifier.weight(1f).aspectRatio(1f), Alignment.Center) {
                        if (day != null) {
                            val sel = selectedDay == day
                            val isToday = today.year == year && today.monthValue == month && today.dayOfMonth == day
                            val future = LocalDate.of(year, month, day).isAfter(today)
                            Box(
                                Modifier.size(36.dp).clip(CircleShape)
                                    .background(when {
                                        sel -> habitColor
                                        isToday -> habitColor.copy(alpha = 0.15f)
                                        else -> Color.Transparent
                                    })
                                    .then(if (isToday && !sel) Modifier.border(1.dp, habitColor, CircleShape) else Modifier)
                                    .clickable(enabled = !future) { onDayClick(day) },
                                Alignment.Center
                            ) {
                                Text(day.toString(), fontSize = 14.sp,
                                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                                    color = when {
                                        sel -> Color.White
                                        future -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                        isWeekend -> Color(0xFFE53935)
                                        else -> MaterialTheme.colorScheme.onSurface
                                    })
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddEditScreen(
    initial: Habit?,
    onSave: (String, String, String, Int, List<Int>, Int, Int, Int) -> Unit,
    onCancel: () -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var desc by remember { mutableStateOf(initial?.description ?: "") }
    var cat by remember { mutableStateOf(initial?.category ?: "Без категории") }
    var goal by remember { mutableStateOf(initial?.goalPerYear ?: 0) }
    var remDaysText by remember {
        mutableStateOf(initial?.reminderDays?.joinToString(",") ?: "")
    }
    var remHour by remember { mutableStateOf(initial?.reminderHour ?: 9) }
    var warnDays by remember { mutableStateOf(initial?.warnDaysBeforeEnd ?: 0) }
    var color by remember { mutableStateOf(initial?.colorValue ?: HABIT_COLORS[0]) }
    var catMenu by remember { mutableStateOf(false) }

    Scaffold(topBar = {
        TopAppBar(title = { Text(if (initial == null) "Новая задача" else "Изменить") },
            navigationIcon = { IconButton(onClick = onCancel) { Icon(Icons.Default.Close, null) } })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize().verticalScroll(rememberScrollState())) {

            OutlinedTextField(value = name, onValueChange = { name = it },
                label = { Text("Название задачи") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)

            Spacer(Modifier.height(12.dp))

            OutlinedTextField(value = desc, onValueChange = { desc = it },
                label = { Text("Описание (необязательно)") },
                modifier = Modifier.fillMaxWidth(), maxLines = 3)

            Spacer(Modifier.height(12.dp))

            // Категория
            ExposedDropdownMenuBox(
                expanded = catMenu,
                onExpandedChange = { catMenu = !catMenu }
            ) {
                OutlinedTextField(
                    value = cat,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Категория") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = catMenu) },
                    modifier = Modifier.menuAnchor().fillMaxWidth()
                )
                ExposedDropdownMenu(expanded = catMenu, onDismissRequest = { catMenu = false }) {
                    CATEGORIES.forEach { c ->
                        DropdownMenuItem(
                            text = { Text(c) },
                            onClick = { cat = c; catMenu = false }
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Text("🎨 Цвет задачи", fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
                HABIT_COLORS.forEach { c ->
                    val sel = c == color
                    Box(Modifier.size(36.dp).clip(CircleShape).background(Color(c))
                        .then(if (sel) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                        .clickable { color = c }, Alignment.Center) {
                        if (sel) Icon(Icons.Default.Check, null, tint = Color.White,
                            modifier = Modifier.size(20.dp))
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            Text("🎯 Цель: месяцев в году", fontWeight = FontWeight.Medium)
            Text(if (goal == 0) "Без цели" else "$goal из 12",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(goal.toFloat(), { goal = it.toInt() }, valueRange = 0f..12f, steps = 11)

            Spacer(Modifier.height(12.dp))

            // Дни напоминания (несколько через запятую)
            Text("🔔 Дни месяца для напоминания", fontWeight = FontWeight.Medium)
            OutlinedTextField(
                value = remDaysText,
                onValueChange = { remDaysText = it },
                placeholder = { Text("Например: 5, 25") },
                modifier = Modifier.fillMaxWidth(), singleLine = true
            )
            Text("Через запятую, от 1 до 28. Пусто — без напоминания",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

            val parsedDays = remDaysText.split(",").mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..28 }

            if (parsedDays.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("⏰ Время напоминания", fontWeight = FontWeight.Medium)
                Text(String.format("%02d:00", remHour),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
                Slider(remHour.toFloat(), { remHour = it.toInt() }, valueRange = 0f..23f, steps = 22)
            }

            Spacer(Modifier.height(12.dp))

            // Предупреждение перед концом месяца
            Text("⚠ Предупредить за N дней до конца месяца", fontWeight = FontWeight.Medium)
            Text(if (warnDays == 0) "Не предупреждать" else "За $warnDays дн.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(warnDays.toFloat(), { warnDays = it.toInt() }, valueRange = 0f..15f, steps = 14)

            Spacer(Modifier.height(24.dp))
            Button(
                onClick = { onSave(name, desc, cat, goal, parsedDays, remHour, warnDays, color) },
                enabled = name.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) { Text("Сохранить") }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: HabitViewModel, onBack: () -> Unit, onTrash: () -> Unit) {
    val mode by vm.themeMode
    val sundayFirst by vm.sundayFirst
    val trash by vm.trash
    val ctx = LocalContext.current

    Scaffold(topBar = {
        TopAppBar(title = { Text("Настройки") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, null) } })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize().verticalScroll(rememberScrollState())) {
            Text("🌙 Тема оформления", fontWeight = FontWeight.Medium, fontSize = 16.sp)
            Spacer(Modifier.height(8.dp))
            ThemeMode.values().forEach { m ->
                Row(Modifier.fillMaxWidth().clickable { vm.setTheme(m) }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = mode == m, onClick = { vm.setTheme(m) })
                    Spacer(Modifier.width(8.dp))
                    Text(when (m) { ThemeMode.LIGHT -> "Светлая"; ThemeMode.DARK -> "Тёмная"; ThemeMode.SYSTEM -> "Как в системе" },
                        fontSize = 16.sp)
                }
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))

            Text("📅 Календарь", fontWeight = FontWeight.Medium, fontSize = 16.sp)
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = sundayFirst, onCheckedChange = { vm.setSundayFirst(it) })
                Spacer(Modifier.width(8.dp))
                Text("Начинать неделю с воскресенья", fontSize = 15.sp)
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))

            Text("🗑 Корзина", fontWeight = FontWeight.Medium, fontSize = 16.sp)
            Text("Удалённые задачи хранятся здесь и могут быть восстановлены",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onTrash, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Delete, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Открыть корзину (${trash.size})")
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))

            Text("📄 Экспорт PDF", fontWeight = FontWeight.Medium, fontSize = 16.sp)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = {
                val f = vm.exportPdf(LocalDate.now().year)
                if (f != null) {
                    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(intent, "Отправить PDF"))
                } else {
                    android.widget.Toast.makeText(ctx, "Ошибка PDF", android.widget.Toast.LENGTH_LONG).show()
                }
            }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.PictureAsPdf, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("PDF сводка за ${LocalDate.now().year} год")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(vm: HabitViewModel, onBack: () -> Unit) {
    val trash by vm.trash
    Scaffold(topBar = {
        TopAppBar(title = { Text("Корзина") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, null) } })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize()) {
            if (trash.isEmpty()) {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text("Корзина пуста", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn {
                    items(trash) { h ->
                        Card(Modifier.fillMaxWidth().padding(vertical = 6.dp), RoundedCornerShape(12.dp)) {
                            Column(Modifier.padding(16.dp)) {
                                Text(h.name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                                if (h.description.isNotBlank())
                                    Text(h.description, fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.height(8.dp))
                                Row {
                                    TextButton(onClick = { vm.restoreFromTrash(h.id) }) {
                                        Icon(Icons.Default.Restore, null, Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Восстановить")
                                    }
                                    TextButton(onClick = { vm.deleteForever(h.id) }) {
                                        Text("Удалить навсегда", color = Color(0xFFE53935))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YearScreen(vm: HabitViewModel, onBack: () -> Unit) {
    val habits by vm.habits
    var year by remember { mutableStateOf(LocalDate.now().year) }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Сводка за $year") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, null) } },
            actions = {
                IconButton(onClick = { year-- }) { Icon(Icons.Default.ChevronLeft, null) }
                IconButton(onClick = { year++ }) { Icon(Icons.Default.ChevronRight, null) }
            })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize()) {
            if (habits.isEmpty()) Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("Нет задач", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else Row(Modifier.horizontalScroll(rememberScrollState())) {
                Column {
                    Row {
                        Text("Задача", Modifier.width(140.dp), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        listOf("Я","Ф","М","А","М","И","И","А","С","О","Н","Д").forEach {
                            Text(it, Modifier.width(28.dp), textAlign = TextAlign.Center,
                                fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        Text("Итог", Modifier.width(60.dp), textAlign = TextAlign.Center,
                            fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    habits.forEach { h ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.width(140.dp)) {
                                Text(h.name, fontSize = 13.sp, maxLines = 2)
                                if (h.category != "Без категории")
                                    Text(h.category, fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            (1..12).forEach { m ->
                                val d = h.isDoneIn(year, m)
                                val sk = h.isSkippedIn(year, m)
                                Box(Modifier.width(28.dp).height(32.dp), Alignment.Center) {
                                    Text(
                                        when { d -> "✓"; sk -> "—"; else -> "·" },
                                        color = when {
                                            d -> habitColor(h.colorValue)
                                            sk -> Color(0xFF9E9E9E)
                                            else -> Color(0xFFBDBDBD)
                                        },
                                        fontWeight = if (d) FontWeight.Bold else FontWeight.Normal,
                                        fontSize = 16.sp
                                    )
                                }
                            }
                            val dc = h.monthsDoneInYear(year)
                            val ok = h.goalPerYear > 0 && dc >= h.goalPerYear
                            Text("$dc/12", Modifier.width(60.dp), textAlign = TextAlign.Center,
                                fontSize = 13.sp,
                                color = when {
                                    h.goalPerYear == 0 -> Color.Gray
                                    ok -> Color(0xFF4CAF50)
                                    else -> Color(0xFFFFA000)
                                },
                                fontWeight = FontWeight.Medium)
                        }
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    }
                }
            }
        }
    }
}

fun shareText(ctx: Context, subject: String, text: String) {
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    ctx.startActivity(Intent.createChooser(i, subject))
}
