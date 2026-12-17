package com.example.vrmmate

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sqrt

/**
 * Lets the app accept more than just glTF/GLB/VRM. True "any 3D file"
 * support (FBX, USDZ, Collada, Blender's own format, ...) would need a full
 * native importer library (e.g. Assimp) — too heavy to wire up reliably
 * here. Instead this handles the two other formats people actually run
 * into most: OBJ and STL, both plain-text/simple-binary enough to parse by
 * hand. Converted files become a small synthetic GLB in memory and go
 * through the exact same Filament loading path as everything else.
 *
 * Both converted formats are GEOMETRY ONLY in this version: OBJ's companion
 * .mtl materials/textures aren't read, and STL has no material concept to
 * begin with. Everything renders with one flat default gray material.
 */
object ModelImporter {

    /** Returns GLB bytes Filament's gltfio can load, converting OBJ/STL on
     *  the fly. Returns null if the file is empty or unparseable. */
    fun toGlb(context: Context, uri: Uri): ByteArray? {
        val bytes = context.contentResolver.openInputStream(uri)?.readBytes() ?: return null
        val name = queryDisplayName(context, uri)?.lowercase(Locale.ROOT) ?: ""

        return when {
            name.endsWith(".glb") || name.endsWith(".vrm") -> bytes
            name.endsWith(".gltf") -> bytes // best effort: external .bin/textures won't resolve
            name.endsWith(".obj") -> ObjParser.parseToGlb(bytes)
            name.endsWith(".stl") -> StlParser.parseToGlb(bytes)
            looksLikeGlb(bytes) -> bytes
            else -> StlParser.parseToGlb(bytes) ?: ObjParser.parseToGlb(bytes)
        }
    }

    private fun looksLikeGlb(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        return ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int == 0x46546C67
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    } catch (e: Exception) {
        null
    }
}

/** Wavefront OBJ: text format, "v x y z", "vn x y z", "f a/b/c d/e/f g/h/i". */
private object ObjParser {
    fun parseToGlb(bytes: ByteArray): ByteArray? {
        val text = try { String(bytes, Charsets.UTF_8) } catch (e: Exception) { return null }

        val positions = mutableListOf<FloatArray>()
        val normals = mutableListOf<FloatArray>()
        data class FaceVert(val posIdx: Int, val normIdx: Int)
        val faces = mutableListOf<List<FaceVert>>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"))
            when (parts.getOrNull(0)) {
                "v" -> if (parts.size >= 4) positions.add(
                    floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                )
                "vn" -> if (parts.size >= 4) normals.add(
                    floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                )
                "f" -> {
                    val verts = parts.drop(1).mapNotNull { token ->
                        val seg = token.split("/")
                        val viRaw = seg.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
                        val vi = resolveIndex(viRaw, positions.size)
                        val ni = seg.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                            ?.let { resolveIndex(it, normals.size) } ?: -1
                        FaceVert(vi, ni)
                    }
                    if (verts.size >= 3) faces.add(verts)
                }
            }
        }

        if (positions.isEmpty() || faces.isEmpty()) return null

        val outPositions = mutableListOf<Float>()
        val outNormals = mutableListOf<Float>()

        for (face in faces) {
            // Fan-triangulate n-gons (quads etc.) around the first vertex.
            for (i in 1 until face.size - 1) {
                val a = face[0]; val b = face[i]; val c = face[i + 1]
                if (a.posIdx !in positions.indices || b.posIdx !in positions.indices || c.posIdx !in positions.indices) continue
                val p0 = positions[a.posIdx]; val p1 = positions[b.posIdx]; val p2 = positions[c.posIdx]

                val n0: FloatArray; val n1: FloatArray; val n2: FloatArray
                if (a.normIdx in normals.indices && b.normIdx in normals.indices && c.normIdx in normals.indices) {
                    n0 = normals[a.normIdx]; n1 = normals[b.normIdx]; n2 = normals[c.normIdx]
                } else {
                    val flat = faceNormal(p0, p1, p2)
                    n0 = flat; n1 = flat; n2 = flat
                }

                outPositions.addAll(p0.toList()); outNormals.addAll(n0.toList())
                outPositions.addAll(p1.toList()); outNormals.addAll(n1.toList())
                outPositions.addAll(p2.toList()); outNormals.addAll(n2.toList())
            }
        }

        if (outPositions.isEmpty()) return null
        return GlbBuilder.build(outPositions.toFloatArray(), outNormals.toFloatArray())
    }

    /** OBJ indices are 1-based; negative means "N back from the current end". */
    private fun resolveIndex(raw: Int, countSoFar: Int) = if (raw < 0) countSoFar + raw else raw - 1

    private fun faceNormal(a: FloatArray, b: FloatArray, c: FloatArray): FloatArray {
        val ux = b[0] - a[0]; val uy = b[1] - a[1]; val uz = b[2] - a[2]
        val vx = c[0] - a[0]; val vy = c[1] - a[1]; val vz = c[2] - a[2]
        val nx = uy * vz - uz * vy
        val ny = uz * vx - ux * vz
        val nz = ux * vy - uy * vx
        val len = sqrt(nx * nx + ny * ny + nz * nz).let { if (it < 1e-8f) 1f else it }
        return floatArrayOf(nx / len, ny / len, nz / len)
    }
}

/** STL: binary (80-byte header + uint32 count + 50 bytes/triangle) or ASCII ("solid ... facet normal ... vertex ..."). */
private object StlParser {
    fun parseToGlb(bytes: ByteArray): ByteArray? = parseBinary(bytes) ?: parseAscii(bytes)

    private fun parseBinary(bytes: ByteArray): ByteArray? {
        if (bytes.size < 84) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(80)
        val triCount = buf.int
        if (triCount <= 0 || 84L + triCount.toLong() * 50L != bytes.size.toLong()) return null

        val positions = FloatArray(triCount * 9)
        val normals = FloatArray(triCount * 9)
        for (t in 0 until triCount) {
            val nx = buf.float; val ny = buf.float; val nz = buf.float
            for (v in 0 until 3) {
                val base = (t * 3 + v) * 3
                positions[base] = buf.float; positions[base + 1] = buf.float; positions[base + 2] = buf.float
                normals[base] = nx; normals[base + 1] = ny; normals[base + 2] = nz
            }
            buf.short // per-triangle attribute byte count, unused
        }
        return GlbBuilder.build(positions, normals)
    }

    private fun parseAscii(bytes: ByteArray): ByteArray? {
        val text = try { String(bytes, Charsets.UTF_8) } catch (e: Exception) { return null }
        if (!text.trimStart().startsWith("solid", ignoreCase = true)) return null

        val normalRegex = Regex("facet\\s+normal\\s+(\\S+)\\s+(\\S+)\\s+(\\S+)")
        val vertexRegex = Regex("vertex\\s+(\\S+)\\s+(\\S+)\\s+(\\S+)")

        val positions = mutableListOf<Float>()
        val normals = mutableListOf<Float>()
        var currentNormal = floatArrayOf(0f, 1f, 0f)

        for (line in text.lineSequence()) {
            val t = line.trim()
            normalRegex.find(t)?.let { m ->
                currentNormal = floatArrayOf(
                    m.groupValues[1].toFloatOrNull() ?: 0f,
                    m.groupValues[2].toFloatOrNull() ?: 1f,
                    m.groupValues[3].toFloatOrNull() ?: 0f
                )
            }
            vertexRegex.find(t)?.let { m ->
                positions.add(m.groupValues[1].toFloatOrNull() ?: 0f)
                positions.add(m.groupValues[2].toFloatOrNull() ?: 0f)
                positions.add(m.groupValues[3].toFloatOrNull() ?: 0f)
                normals.add(currentNormal[0]); normals.add(currentNormal[1]); normals.add(currentNormal[2])
            }
        }
        if (positions.isEmpty()) return null
        return GlbBuilder.build(positions.toFloatArray(), normals.toFloatArray())
    }
}

/** Builds a minimal, valid, non-indexed GLB from a flat triangle soup
 *  (every 3 floats = one vertex position / one vertex normal), with one
 *  flat default material. No UVs, no textures, no skinning. */
private object GlbBuilder {
    fun build(positions: FloatArray, normals: FloatArray): ByteArray {
        val vertexCount = positions.size / 3

        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in 0 until vertexCount) {
            val x = positions[i * 3]; val y = positions[i * 3 + 1]; val z = positions[i * 3 + 2]
            if (x < minX) minX = x; if (y < minY) minY = y; if (z < minZ) minZ = z
            if (x > maxX) maxX = x; if (y > maxY) maxY = y; if (z > maxZ) maxZ = z
        }

        val posBytes = positions.size * 4
        val normBytes = normals.size * 4
        val bin = ByteBuffer.allocate(posBytes + normBytes).order(ByteOrder.LITTLE_ENDIAN)
        positions.forEach { bin.putFloat(it) }
        normals.forEach { bin.putFloat(it) }
        val binBytes = bin.array()

        val json = JSONObject().apply {
            put("asset", JSONObject().put("version", "2.0").put("generator", "VrmMate inline importer"))
            put("scene", 0)
            put("scenes", JSONArray().put(JSONObject().put("nodes", JSONArray().put(0))))
            put("nodes", JSONArray().put(JSONObject().put("mesh", 0)))
            put(
                "meshes", JSONArray().put(
                    JSONObject().put(
                        "primitives", JSONArray().put(
                            JSONObject()
                                .put("attributes", JSONObject().put("POSITION", 0).put("NORMAL", 1))
                                .put("material", 0)
                        )
                    )
                )
            )
            put(
                "materials", JSONArray().put(
                    JSONObject().put(
                        "pbrMetallicRoughness", JSONObject()
                            .put("baseColorFactor", JSONArray().put(0.75).put(0.75).put(0.78).put(1.0))
                            .put("metallicFactor", 0.05)
                            .put("roughnessFactor", 0.6)
                    )
                )
            )
            put("buffers", JSONArray().put(JSONObject().put("byteLength", binBytes.size)))
            put(
                "bufferViews", JSONArray()
                    .put(JSONObject().put("buffer", 0).put("byteOffset", 0).put("byteLength", posBytes).put("target", 34962))
                    .put(JSONObject().put("buffer", 0).put("byteOffset", posBytes).put("byteLength", normBytes).put("target", 34962))
            )
            put(
                "accessors", JSONArray()
                    .put(
                        JSONObject().put("bufferView", 0).put("componentType", 5126).put("count", vertexCount)
                            .put("type", "VEC3")
                            .put("min", JSONArray().put(minX.toDouble()).put(minY.toDouble()).put(minZ.toDouble()))
                            .put("max", JSONArray().put(maxX.toDouble()).put(maxY.toDouble()).put(maxZ.toDouble()))
                    )
                    .put(
                        JSONObject().put("bufferView", 1).put("componentType", 5126).put("count", vertexCount)
                            .put("type", "VEC3")
                    )
            )
        }

        var jsonBytes = json.toString().toByteArray(Charsets.UTF_8)
        val jsonPad = (4 - jsonBytes.size % 4) % 4
        if (jsonPad > 0) jsonBytes += ByteArray(jsonPad) { ' '.code.toByte() }

        var binPadded = binBytes
        val binPad = (4 - binPadded.size % 4) % 4
        if (binPad > 0) binPadded += ByteArray(binPad)

        val totalLength = 12 + 8 + jsonBytes.size + 8 + binPadded.size
        val out = ByteBuffer.allocate(totalLength).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67) // magic 'glTF'
        out.putInt(2)          // version
        out.putInt(totalLength)
        out.putInt(jsonBytes.size)
        out.putInt(0x4E4F534A) // 'JSON'
        out.put(jsonBytes)
        out.putInt(binPadded.size)
        out.putInt(0x004E4942) // 'BIN\0'
        out.put(binPadded)
        return out.array()
    }
}
