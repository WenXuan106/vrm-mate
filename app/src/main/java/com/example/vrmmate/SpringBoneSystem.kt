package com.example.vrmmate

import com.google.android.filament.TransformManager
import com.google.android.filament.gltfio.FilamentAsset
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Jiggle physics for VRM "spring bone" chains (hair, skirts, accessories).
 *
 * How it works, at a glance:
 *  1. VRM files are glTF-binary with an extra JSON extension describing
 *     chains of bones that should sway (VRMC_springBone for VRM 1.0,
 *     VRM.secondaryAnimation for VRM 0.x). We pull that JSON straight out
 *     of the .glb container Filament already loaded.
 *  2. Each chain's bone *names* are matched to the entities Filament created
 *     for those glTF nodes.
 *  3. Every frame, each joint's position is simulated with a simple
 *     verlet integrator (inertia + stiffness pulling back to rest pose +
 *     drag damping + gravity), then we solve the small rotation the joint
 *     above it needs so its child actually ends up there, and write that
 *     rotation back with Filament's TransformManager.
 *
 * KNOWN SIMPLIFICATIONS (documented, not hidden):
 *  - No collider support (VRM lets you define capsules/spheres bones should
 *    bounce off of, e.g. the chest/body so hair doesn't clip through it).
 *  - VRM 1.0 lets each joint in a chain override stiffness/drag/gravity;
 *    we just use the first joint's values for the whole chain.
 *  - The chain's tip bone gets a synthetic "child" target (there's no real
 *    node past it) so it still jiggles instead of staying rigid.
 *  - Assumes world-space gravity direction maps directly to the model's
 *    coordinate space (true for standard VRM export orientation).
 */
class SpringBoneSystem private constructor(
    private val chains: List<SpringChain>
) {
    private data class SpringChain(
        val nodeNames: List<String>,
        val stiffness: Float,
        val dragForce: Float,
        val gravityPower: Float,
        val gravityDir: FloatArray
    )

    private class BoundJoint(
        val instance: Int,
        val origLocal: FloatArray,       // 16 floats, captured once at bind time
        val childLocalOffset: FloatArray // 3 floats: local translation of real/synthetic child
    ) {
        var prevTail = FloatArray(3)
        var currentTail = FloatArray(3)
        var initialized = false
    }

    private data class BoundChain(
        val joints: List<BoundJoint>,
        val dragForce: Float,
        val stiffness: Float,
        val gravityPower: Float,
        val gravityDir: FloatArray
    )

    private var bound: List<BoundChain> = emptyList()

    /** Call once after the model finishes loading. */
    fun bind(asset: FilamentAsset, tm: TransformManager) {
        val result = mutableListOf<BoundChain>()
        for (chain in chains) {
            val instances = chain.nodeNames.mapNotNull { name ->
                val entities = asset.getEntitiesByName(name)
                if (entities.isEmpty()) null else tm.getInstance(entities[0])
            }
            if (instances.size < 2) continue // need at least 2 bones to simulate anything

            val joints = mutableListOf<BoundJoint>()
            for (i in instances.indices) {
                val inst = instances[i]
                val localMat = FloatArray(16)
                tm.getTransform(inst, localMat)

                val childOffset: FloatArray = if (i < instances.size - 1) {
                    val childLocal = FloatArray(16)
                    tm.getTransform(instances[i + 1], childLocal)
                    floatArrayOf(childLocal[12], childLocal[13], childLocal[14])
                } else {
                    // Synthetic tip: reuse this joint's own offset-from-parent
                    // direction/length so the last bone still has something
                    // to swing toward.
                    floatArrayOf(localMat[12], localMat[13], localMat[14])
                }

                joints.add(BoundJoint(inst, localMat, childOffset))
            }
            result.add(
                BoundChain(joints, chain.dragForce, chain.stiffness, chain.gravityPower, chain.gravityDir)
            )
        }
        bound = result
    }

    /** Call every frame with the real elapsed time (clamped upstream). */
    fun update(tm: TransformManager, dt: Float) {
        if (bound.isEmpty()) return
        for (chain in bound) {
            for (joint in chain.joints) {
                stepJoint(tm, joint, chain)
            }
        }
    }

    private fun stepJoint(tm: TransformManager, joint: BoundJoint, chain: BoundChain) {
        val parentWorld = FloatArray(16)
        tm.getWorldTransform(joint.instance, parentWorld)

        val parentPos = floatArrayOf(parentWorld[12], parentWorld[13], parentWorld[14])
        val childRestWorld = transformPoint(parentWorld, joint.childLocalOffset)
        val restLength = dist(parentPos, childRestWorld)
        if (restLength < 1e-5f) return
        val boneDir = normalize(sub(childRestWorld, parentPos))

        if (!joint.initialized) {
            joint.currentTail = childRestWorld.copyOf()
            joint.prevTail = childRestWorld.copyOf()
            joint.initialized = true
        }

        val inertia = scale(sub(joint.currentTail, joint.prevTail), 1f - chain.dragForce)
        val stiffnessPull = scale(boneDir, chain.stiffness)
        val gravity = scale(normalize(chain.gravityDir), chain.gravityPower)

        var nextTail = add(add(add(joint.currentTail, inertia), stiffnessPull), gravity)
        // Keep the bone a rigid length from its parent — only the direction springs.
        nextTail = add(parentPos, scale(normalize(sub(nextTail, parentPos)), restLength))

        joint.prevTail = joint.currentTail
        joint.currentTail = nextTail

        val desiredDir = normalize(sub(nextTail, parentPos))
        val deltaRotWorld = quatFromToRotation(boneDir, desiredDir)
        val restWorldRot = matToQuat(parentWorld)
        val newWorldRot = quatMultiply(deltaRotWorld, restWorldRot)

        val actualParent = tm.getParent(joint.instance)
        val parentWorldRot = if (actualParent != 0) {
            val m = FloatArray(16)
            tm.getWorldTransform(actualParent, m)
            matToQuat(m)
        } else {
            floatArrayOf(0f, 0f, 0f, 1f)
        }
        val newLocalRot = quatMultiply(quatConjugate(parentWorldRot), newWorldRot)

        val newLocal = composeMatrix(
            floatArrayOf(joint.origLocal[12], joint.origLocal[13], joint.origLocal[14]),
            newLocalRot,
            localScaleOf(joint.origLocal)
        )
        tm.setTransform(joint.instance, newLocal)
    }

    // ---- small math helpers (world-space Vec3 / quaternion ops) ----

    private fun sub(a: FloatArray, b: FloatArray) = floatArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])
    private fun add(a: FloatArray, b: FloatArray) = floatArrayOf(a[0] + b[0], a[1] + b[1], a[2] + b[2])
    private fun scale(a: FloatArray, s: Float) = floatArrayOf(a[0] * s, a[1] * s, a[2] * s)
    private fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    private fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0]
    )
    private fun length(a: FloatArray) = sqrt(dot(a, a))
    private fun dist(a: FloatArray, b: FloatArray) = length(sub(a, b))
    private fun normalize(a: FloatArray): FloatArray {
        val l = length(a)
        return if (l < 1e-6f) floatArrayOf(0f, 1f, 0f) else floatArrayOf(a[0] / l, a[1] / l, a[2] / l)
    }

    private fun transformPoint(m: FloatArray, p: FloatArray): FloatArray {
        // m is column-major 4x4; p is a local point.
        val x = m[0] * p[0] + m[4] * p[1] + m[8] * p[2] + m[12]
        val y = m[1] * p[0] + m[5] * p[1] + m[9] * p[2] + m[13]
        val z = m[2] * p[0] + m[6] * p[1] + m[10] * p[2] + m[14]
        return floatArrayOf(x, y, z)
    }

    private fun localScaleOf(m: FloatArray): FloatArray {
        val sx = length(floatArrayOf(m[0], m[1], m[2]))
        val sy = length(floatArrayOf(m[4], m[5], m[6]))
        val sz = length(floatArrayOf(m[8], m[9], m[10]))
        return floatArrayOf(sx, sy, sz)
    }

    /** Extract a rotation quaternion from a column-major 4x4 (ignores scale/translation). */
    private fun matToQuat(m: FloatArray): FloatArray {
        val sx = length(floatArrayOf(m[0], m[1], m[2])).coerceAtLeast(1e-6f)
        val sy = length(floatArrayOf(m[4], m[5], m[6])).coerceAtLeast(1e-6f)
        val sz = length(floatArrayOf(m[8], m[9], m[10])).coerceAtLeast(1e-6f)
        val m00 = m[0] / sx; val m10 = m[1] / sx; val m20 = m[2] / sx
        val m01 = m[4] / sy; val m11 = m[5] / sy; val m21 = m[6] / sy
        val m02 = m[8] / sz; val m12 = m[9] / sz; val m22 = m[10] / sz

        val trace = m00 + m11 + m22
        return if (trace > 0f) {
            val s = sqrt(trace + 1f) * 2f
            floatArrayOf((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
        } else if (m00 > m11 && m00 > m22) {
            val s = sqrt(1f + m00 - m11 - m22) * 2f
            floatArrayOf(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
        } else if (m11 > m22) {
            val s = sqrt(1f + m11 - m00 - m22) * 2f
            floatArrayOf((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
        } else {
            val s = sqrt(1f + m22 - m00 - m11) * 2f
            floatArrayOf((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
        }
    }

    private fun quatConjugate(q: FloatArray) = floatArrayOf(-q[0], -q[1], -q[2], q[3])

    private fun quatMultiply(a: FloatArray, b: FloatArray): FloatArray {
        val (ax, ay, az, aw) = a
        val (bx, by, bz, bw) = b
        return floatArrayOf(
            aw * bx + ax * bw + ay * bz - az * by,
            aw * by - ax * bz + ay * bw + az * bx,
            aw * bz + ax * by - ay * bx + az * bw,
            aw * bw - ax * bx - ay * by - az * bz
        )
    }

    /** Shortest-arc rotation that takes unit vector `from` to unit vector `to`. */
    private fun quatFromToRotation(from: FloatArray, to: FloatArray): FloatArray {
        val d = dot(from, to).coerceIn(-1f, 1f)
        if (d > 0.99999f) return floatArrayOf(0f, 0f, 0f, 1f)
        if (d < -0.99999f) {
            // 180 degrees: pick any perpendicular axis.
            var axis = cross(floatArrayOf(1f, 0f, 0f), from)
            if (length(axis) < 1e-4f) axis = cross(floatArrayOf(0f, 1f, 0f), from)
            axis = normalize(axis)
            return floatArrayOf(axis[0], axis[1], axis[2], 0f)
        }
        val axis = cross(from, to)
        val s = sqrt((1f + d) * 2f)
        val invS = 1f / s
        return floatArrayOf(axis[0] * invS, axis[1] * invS, axis[2] * invS, s * 0.5f)
    }

    private fun composeMatrix(t: FloatArray, q: FloatArray, scale: FloatArray): FloatArray {
        val (x, y, z, w) = q
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z

        val m = FloatArray(16)
        m[0] = (1f - 2f * (yy + zz)) * scale[0]
        m[1] = (2f * (xy + wz)) * scale[0]
        m[2] = (2f * (xz - wy)) * scale[0]
        m[3] = 0f

        m[4] = (2f * (xy - wz)) * scale[1]
        m[5] = (1f - 2f * (xx + zz)) * scale[1]
        m[6] = (2f * (yz + wx)) * scale[1]
        m[7] = 0f

        m[8] = (2f * (xz + wy)) * scale[2]
        m[9] = (2f * (yz - wx)) * scale[2]
        m[10] = (1f - 2f * (xx + yy)) * scale[2]
        m[11] = 0f

        m[12] = t[0]; m[13] = t[1]; m[14] = t[2]; m[15] = 1f
        return m
    }

    private operator fun FloatArray.component1() = this[0]
    private operator fun FloatArray.component2() = this[1]
    private operator fun FloatArray.component3() = this[2]
    private operator fun FloatArray.component4() = this[3]

    companion object {
        /** Parses spring chains out of raw .glb/.vrm bytes. Returns an empty,
         *  harmless system if the file has no spring bone extension at all. */
        fun parse(glbBytes: ByteArray): SpringBoneSystem {
            val json = extractGlbJson(glbBytes) ?: return SpringBoneSystem(emptyList())
            val names = nodeNames(json)
            val chains = parseChains(json, names)
            return SpringBoneSystem(chains)
        }

        private fun extractGlbJson(bytes: ByteArray): JSONObject? {
            if (bytes.size < 12) return null
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = buf.int
            if (magic != 0x46546C67) {
                return try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (e: Exception) { null }
            }
            buf.int // version
            buf.int // total length
            while (buf.remaining() >= 8) {
                val chunkLength = buf.int
                val chunkType = buf.int
                if (chunkType == 0x4E4F534A) { // 'JSON'
                    val jsonBytes = ByteArray(chunkLength)
                    buf.get(jsonBytes)
                    return try { JSONObject(String(jsonBytes, Charsets.UTF_8)) } catch (e: Exception) { null }
                } else {
                    if (buf.remaining() < chunkLength) break
                    buf.position(buf.position() + chunkLength)
                }
            }
            return null
        }

        private fun nodeNames(root: JSONObject): List<String> {
            val nodes = root.optJSONArray("nodes") ?: return emptyList()
            return (0 until nodes.length()).map { nodes.getJSONObject(it).optString("name", "") }
        }

        private fun parseChains(root: JSONObject, names: List<String>): List<SpringChain> {
            val chains = mutableListOf<SpringChain>()
            val extensions = root.optJSONObject("extensions") ?: return chains

            extensions.optJSONObject("VRMC_springBone")?.let { sb ->
                val springs = sb.optJSONArray("springs") ?: JSONArray()
                for (si in 0 until springs.length()) {
                    val spring = springs.getJSONObject(si)
                    val joints = spring.optJSONArray("joints") ?: continue
                    if (joints.length() < 2) continue
                    val nodeIdx = mutableListOf<Int>()
                    var stiffness = 1f; var drag = 0.4f; var gravityPower = 0f
                    var gDir = floatArrayOf(0f, -1f, 0f)
                    for (ji in 0 until joints.length()) {
                        val j = joints.getJSONObject(ji)
                        nodeIdx.add(j.optInt("node"))
                        if (ji == 0) {
                            stiffness = j.optDouble("stiffness", 1.0).toFloat()
                            drag = j.optDouble("dragForce", 0.4).toFloat()
                            gravityPower = j.optDouble("gravityPower", 0.0).toFloat()
                            j.optJSONObject("gravityDir")?.let { g ->
                                gDir = floatArrayOf(
                                    g.optDouble("x", 0.0).toFloat(),
                                    g.optDouble("y", -1.0).toFloat(),
                                    g.optDouble("z", 0.0).toFloat()
                                )
                            }
                        }
                    }
                    val chainNames = nodeIdx.mapNotNull { idx -> names.getOrNull(idx)?.takeIf { it.isNotEmpty() } }
                    if (chainNames.size >= 2) {
                        chains.add(SpringChain(chainNames, stiffness, drag, gravityPower, gDir))
                    }
                }
            }

            extensions.optJSONObject("VRM")?.optJSONObject("secondaryAnimation")?.let { sa ->
                val groups = sa.optJSONArray("boneGroups") ?: JSONArray()
                for (gi in 0 until groups.length()) {
                    val group = groups.getJSONObject(gi)
                    val bones = group.optJSONArray("bones") ?: continue
                    if (bones.length() < 1) continue
                    val nodeIdx = (0 until bones.length()).map { bones.getInt(it) }
                    val stiffness = group.optDouble("stiffiness", 1.0).toFloat() // yes, VRM0 spec typo
                    val drag = group.optDouble("dragForce", 0.4).toFloat()
                    val gravityPower = group.optDouble("gravityPower", 0.0).toFloat()
                    var gDir = floatArrayOf(0f, -1f, 0f)
                    group.optJSONObject("gravityDir")?.let { g ->
                        gDir = floatArrayOf(
                            g.optDouble("x", 0.0).toFloat(),
                            g.optDouble("y", -1.0).toFloat(),
                            g.optDouble("z", 0.0).toFloat()
                        )
                    }
                    val chainNames = nodeIdx.mapNotNull { idx -> names.getOrNull(idx)?.takeIf { it.isNotEmpty() } }
                    if (chainNames.size >= 2) {
                        chains.add(SpringChain(chainNames, stiffness, drag, gravityPower, gDir))
                    }
                }
            }

            return chains
        }
    }
}
