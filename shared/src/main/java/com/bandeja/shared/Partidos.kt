package com.bandeja.shared

import org.json.JSONArray
import org.json.JSONObject

/**
 * Partidos guardados: "padel-AAAA-MM-DD-HHMM" con el mismo formato que la web
 * {fecha, inicio, dur, ganador, terminado, marcador, sets:[[azul,verde,tipo]], setsG, ptos, pm, pmax, pmin, kcal, hr:[[seg,bpm]], reglas, nota, unSet}.
 */
object Partidos {
    fun clave(inicioMs: Long) = "padel-" + Fechas.clave(inicioMs)

    /** Convierte el JSON que exporta el marcador en el documento del historial. */
    fun desdeExport(j: JSONObject, unSet: Boolean): Pair<String, JSONObject> {
        val inicio = Fechas.desdeIso(j.optString("inicio")) ?: System.currentTimeMillis()
        val p = j.optJSONObject("pulsaciones") ?: JSONObject()
        val sg = j.optJSONObject("sets_ganados") ?: JSONObject()
        val pg = j.optJSONObject("puntos_ganados") ?: JSONObject()
        val sets = JSONArray()
        j.optJSONArray("sets")?.let { a ->
            for (i in 0 until a.length()) {
                val s = a.optJSONObject(i) ?: continue
                sets.put(JSONArray().apply { put(s.optInt("azul")); put(s.optInt("verde")); put(s.optString("tipo", "normal")) })
            }
        }
        val hr = JSONArray()
        p.optJSONArray("muestras")?.let { a ->
            for (i in 0 until a.length()) {
                val m = a.optJSONObject(i) ?: continue
                hr.put(JSONArray().apply { put(m.optLong("segundo")); put(m.optInt("bpm")) })
            }
        }
        val doc = JSONObject().apply {
            put("fecha", j.optString("fecha"))
            put("inicio", j.optString("inicio"))
            put("dur", j.optLong("duracion_segundos"))
            put("ganador", j.opt("ganador") ?: JSONObject.NULL)
            put("terminado", j.optBoolean("terminado", true))
            put("marcador", j.optString("marcador"))
            put("sets", sets)
            put("setsG", JSONArray().apply { put(sg.optInt("azul")); put(sg.optInt("verde")) })
            put("ptos", JSONArray().apply { put(pg.optInt("azul")); put(pg.optInt("verde")) })
            put("pm", p.opt("media") ?: JSONObject.NULL)
            put("pmax", p.opt("maxima") ?: JSONObject.NULL)
            put("pmin", p.opt("minima") ?: JSONObject.NULL)
            put("kcal", p.opt("calorias") ?: JSONObject.NULL)
            put("hr", hr)
            put("reglas", j.optJSONObject("reglas")?.optString("cuarenta_iguales") ?: JSONObject.NULL)
            put("unSet", unSet)
            put("src", "reloj")
        }
        return clave(inicio) to doc
    }

    data class Resumen(
        val key: String,
        val inicio: Long,
        val sets: List<Triple<Int, Int, String>>,
        val ganador: String?,
        val terminado: Boolean,
        val dur: Long,
        val pm: Int?,
        val kcal: Int?,
        val unSet: Boolean,
        val nota: String,
        /** "partido", "entreno" o "clase". */
        val clase: String = "partido",
    )

    fun leer(key: String): Resumen? {
        val d = Docs.get(key) ?: return null
        val inicio = Fechas.desdeIso(d.optString("inicio")) ?: inicioDeClave(key)
        val a = d.optJSONArray("sets") ?: JSONArray()
        val sets = (0 until a.length()).mapNotNull { i ->
            a.optJSONArray(i)?.let { Triple(it.optInt(0), it.optInt(1), it.optString(2, "normal")) }
        }
        return Resumen(key, inicio, sets, d.optString("ganador").takeIf { it == "azul" || it == "verde" },
            d.optBoolean("terminado", true), d.optLong("dur"),
            if (d.isNull("pm")) null else d.optInt("pm"), kcal(d),
            d.optBoolean("unSet", sets.size == 1 && d.optBoolean("terminado", true)), d.optString("nota"),
            d.optString("clase").ifEmpty { "partido" })
    }

    fun inicioDeClave(key: String): Long = runCatching {
        java.text.SimpleDateFormat("yyyy-MM-dd-HHmm", java.util.Locale.US).parse(key.substringAfter('-'))!!.time
    }.getOrDefault(0L)

    fun todos(): List<Resumen> = Docs.keys("padel-").mapNotNull { leer(it) }.sortedByDescending { it.inicio }

    /**
     * Calorías por minuto en sus partidos de verdad (los grabados con el reloj, de 10 min o más).
     * Sin partidos grabados: 0,042 × (peso × 2,2) kcal/min (unas 7,7 con su peso). Keytel a pulso supuesto daba de más.
     */
    fun kcalPorMinuto(): Double {
        var kcal = 0.0; var min = 0.0
        Docs.keys("padel-").forEach { k ->
            val d = Docs.get(k) ?: return@forEach
            if (d.optString("src") == "manual" || d.optBoolean("kcalEst") || d.isNull("kcal")) return@forEach
            val m = d.optLong("dur") / 60.0
            val c = d.optDouble("kcal", 0.0)
            if (m >= 10 && c > 0) { kcal += c; min += m }
        }
        return if (min > 0) kcal / min else 0.042 * Kcal.PESO * 2.2
    }

    /** Pulso medio de sus partidos grabados (para los apuntados a mano), o null si no hay. */
    private fun pulsoMedio(): Int? {
        val l = Docs.keys("padel-").mapNotNull { k -> Docs.get(k)?.takeIf { it.optString("src") != "manual" && !it.isNull("pm") }?.optInt("pm") }
            .filter { it > 0 }
        return if (l.isEmpty()) null else l.average().toInt()
    }

    /** Calorías del partido: las estimadas se recalculan siempre con la estimación actual. */
    fun kcal(d: JSONObject): Int? = when {
        d.optBoolean("kcalEst") -> kcalEstimadas(d.optLong("dur"))
        d.isNull("kcal") || !d.has("kcal") -> null
        else -> d.optInt("kcal")
    }

    fun kcalEstimadas(durSeg: Long): Int = Math.round(kcalPorMinuto() * durSeg / 60.0).toInt()

    /** Partido apuntado a mano en el móvil (no se grabó con el reloj). */
    fun crear(inicio: Long, sets: List<Pair<Int, Int>>, nota: String, unSet: Boolean, durSeg: Long, clase: String = "partido") {
        var t = inicio
        while (Docs.get(clave(t)) != null) t += 60_000 // no pisar otro partido a la misma hora
        val k = clave(t)
        Docs.put(k, JSONObject().apply {
            put("fecha", Fechas.dia(t)); put("inicio", Fechas.iso(t)); put("dur", durSeg)
            put("terminado", true); put("ptos", JSONArray().put(0).put(0))
            // Calorías (y pulso medio) estimados con lo que gasta en sus partidos grabados con el reloj.
            put("pm", pulsoMedio() ?: JSONObject.NULL); put("pmax", JSONObject.NULL); put("pmin", JSONObject.NULL)
            put("kcal", kcalEstimadas(durSeg)); put("kcalEst", true)
            put("hr", JSONArray()); put("reglas", JSONObject.NULL); put("src", "manual")
            put("sets", JSONArray())
        })
        editar(k, sets, nota, unSet, null, durSeg, clase)
    }

    /**
     * Entrenos del mismo día (sets sueltos a 1 set): se juntan en un solo partido con todos sus sets (en orden),
     * tiempo y kcal sumados, pulso medio ponderado y el máximo. Se queda el primero y se borran los demás.
     */
    fun juntarEntrenos() {
        val grupos = Docs.keys("padel-").mapNotNull { k -> Docs.get(k)?.let { k to it } }
            .filter { (_, d) -> d.optString("clase") == "entreno" }
            .groupBy { (k, d) -> d.optString("fecha").ifEmpty { k.removePrefix("padel-").take(10) } }
        grupos.values.filter { it.size > 1 }.forEach { g ->
            val orden = g.sortedBy { it.first }
            val (k0, d0) = orden.first()
            val sets = JSONArray(); val hr = JSONArray()
            var ga = 0; var gb = 0; var pa = 0; var pb = 0
            var dur = 0L; var kcal = 0; var est = false; var sumaPm = 0L; var durPm = 0L
            var pmax: Int? = null; var pmin: Int? = null
            val notas = ArrayList<String>()
            orden.forEach { (_, d) ->
                d.optJSONArray("sets")?.let { a -> (0 until a.length()).forEach { i -> a.optJSONArray(i)?.let { x ->
                    sets.put(x); if (x.optInt(0) > x.optInt(1)) ga++ else if (x.optInt(1) > x.optInt(0)) gb++ } } }
                d.optJSONArray("hr")?.let { a -> (0 until a.length()).forEach { hr.put(a.opt(it)) } }
                d.optJSONArray("ptos")?.let { pa += it.optInt(0); pb += it.optInt(1) }
                val du = d.optLong("dur"); dur += du
                kcal += kcal(d) ?: 0; if (d.optBoolean("kcalEst")) est = true
                if (!d.isNull("pm") && d.has("pm") && du > 0) { sumaPm += d.optInt("pm") * du; durPm += du }
                if (!d.isNull("pmax") && d.has("pmax")) pmax = maxOf(pmax ?: 0, d.optInt("pmax"))
                if (!d.isNull("pmin") && d.has("pmin")) pmin = minOf(pmin ?: 999, d.optInt("pmin"))
                d.optString("nota").takeIf { it.isNotBlank() && it !in notas }?.let { notas += it }
            }
            d0.put("sets", sets); d0.put("hr", hr); d0.put("ptos", JSONArray().put(pa).put(pb))
            d0.put("setsG", JSONArray().put(ga).put(gb))
            d0.put("marcador", (0 until sets.length()).joinToString(" ") { "${sets.getJSONArray(it).optInt(0)}-${sets.getJSONArray(it).optInt(1)}" })
            d0.put("ganador", if (ga > gb) "azul" else if (gb > ga) "verde" else JSONObject.NULL)
            d0.put("dur", dur); d0.put("kcal", kcal); d0.put("kcalEst", est)
            d0.put("pm", if (durPm > 0) (sumaPm / durPm).toInt() else JSONObject.NULL)
            d0.put("pmax", pmax ?: JSONObject.NULL); d0.put("pmin", pmin ?: JSONObject.NULL)
            d0.put("nota", notas.joinToString(" · ")); d0.put("unSet", false); d0.put("terminado", true)
            Docs.put(k0, d0)
            orden.drop(1).forEach { (k, _) -> Docs.delete(k) }
        }
    }

    /** Guarda los cambios hechos a mano en el móvil. */
    fun editar(key: String, sets: List<Pair<Int, Int>>, nota: String, unSet: Boolean, nuevaFecha: Long?, durSeg: Long? = null, clase: String? = null) {
        val d = Docs.get(key) ?: return
        if (durSeg != null) {
            d.put("dur", durSeg)
            if (d.optBoolean("kcalEst")) d.put("kcal", kcalEstimadas(durSeg))
        }
        val arr = JSONArray()
        var ga = 0; var gb = 0
        sets.forEach { (a, b) ->
            arr.put(JSONArray().apply { put(a); put(b); put("normal") })
            if (a > b) ga++ else if (b > a) gb++
        }
        d.put("sets", arr)
        d.put("setsG", JSONArray().apply { put(ga); put(gb) })
        d.put("marcador", sets.joinToString(" ") { "${it.first}-${it.second}" })
        d.put("ganador", if (ga > gb) "azul" else if (gb > ga) "verde" else JSONObject.NULL)
        d.put("nota", nota)
        d.put("unSet", unSet)
        // Editado a mano con ganador (1 set ganado, o 2 en partido a 3 sets): queda terminado.
        if (if (unSet) ga != gb else (ga >= 2 || gb >= 2)) d.put("terminado", true)
        if (clase != null) d.put("clase", clase)
        if (nuevaFecha != null && clave(nuevaFecha) != key) {
            d.put("inicio", Fechas.iso(nuevaFecha))
            d.put("fecha", Fechas.dia(nuevaFecha))
            Docs.delete(key)
            Docs.put(clave(nuevaFecha), d)
        } else Docs.put(key, d)
        juntarEntrenos()
    }
}
