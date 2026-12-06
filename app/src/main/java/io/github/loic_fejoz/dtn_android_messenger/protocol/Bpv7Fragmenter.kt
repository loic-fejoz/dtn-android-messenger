package io.github.loic_fejoz.dtn_android_messenger.protocol

class BundleCannotBeFragmentedException(message: String) : IllegalStateException(message)

/**
 * RFC 9171 §5.8 BPv7 proactive fragmentation and reassembly.
 */
object Bpv7Fragmenter {
    data class FragmentSlice(
        val offset: Long,
        val data: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false
            other as FragmentSlice
            if (offset != other.offset) return false
            if (!data.contentEquals(other.data)) return false
            return true
        }

        override fun hashCode(): Int {
            var result = offset.hashCode()
            result = 31 * result + data.contentHashCode()
            return result
        }
    }

    /**
     * Proactively fragments [bundle] into autonomous BPv7 fragment bundles whose serialized
     * CBOR length is at most [maxBundleSize] octets.
     *
     * Returns a single-element list containing the serialized [bundle] if it already fits.
     * Throws [BundleCannotBeFragmentedException] if `FLAG_MUST_NOT_FRAGMENT` is set.
     */
    fun fragmentBundle(
        bundle: Bundle,
        maxBundleSize: Int,
    ): List<ByteArray> {
        require(maxBundleSize > 0) { "maxBundleSize must be > 0" }
        val fullBytes = Bpv7Parser.serialize(bundle)
        if (fullBytes.size <= maxBundleSize) {
            return listOf(fullBytes)
        }

        val primary = bundle.primaryBlock
        if ((primary.bundleControlFlags and PrimaryBlock.FLAG_MUST_NOT_FRAGMENT) != 0L) {
            throw BundleCannotBeFragmentedException(
                "Bundle (${fullBytes.size}B) exceeds M_eff ($maxBundleSize B) and has FLAG_MUST_NOT_FRAGMENT set",
            )
        }

        val payloadBytes = bundle.payloadBlock.data
        if (payloadBytes.isEmpty()) {
            throw IllegalArgumentException(
                "Cannot fragment bundle with empty payload (${fullBytes.size}B > $maxBundleSize B)",
            )
        }

        val baseOffset = primary.fragmentOffset ?: 0L
        val totalAppLen = primary.totalApplicationDataLength ?: payloadBytes.size.toLong()
        val fragmentFlags = primary.bundleControlFlags or PrimaryBlock.FLAG_IS_FRAGMENT

        val fragments = mutableListOf<ByteArray>()
        var cursor = 0
        var fragmentIndex = 0

        while (cursor < payloadBytes.size) {
            val isFirst = fragmentIndex == 0
            val currentOffset = baseOffset + cursor.toLong()

            fun buildCandidate(sliceLen: Int): ByteArray {
                val slice = payloadBytes.copyOfRange(cursor, cursor + sliceLen)
                val fragPrimary =
                    primary.copy(
                        bundleControlFlags = fragmentFlags,
                        crc = null,
                        fragmentOffset = currentOffset,
                        totalApplicationDataLength = totalAppLen,
                    )
                val fragBundle =
                    Bundle(
                        primaryBlock = fragPrimary,
                        payloadBlock = bundle.payloadBlock.copy(data = slice),
                        hopCountBlock = bundle.hopCountBlock?.takeIf { isFirst || it.blockControlFlags.mustReplicate() },
                        bibBlocks =
                            if (isFirst) {
                                bundle.bibBlocks
                            } else {
                                bundle.bibBlocks.filter { it.blockControlFlags.mustReplicate() }
                            },
                        previousNodeBlock = bundle.previousNodeBlock?.takeIf { isFirst || it.blockControlFlags.mustReplicate() },
                        sprayPermitBlock = bundle.sprayPermitBlock?.takeIf { isFirst || it.blockControlFlags.mustReplicate() },
                        meshRoutingBlock = bundle.meshRoutingBlock?.takeIf { isFirst || it.blockControlFlags.mustReplicate() },
                        trebBlock = bundle.trebBlock?.takeIf { isFirst || it.blockControlFlags.mustReplicate() },
                        unknownBlocks =
                            if (isFirst) {
                                bundle.unknownBlocks
                            } else {
                                bundle.unknownBlocks.filter { it.blockControlFlags.mustReplicate() }
                            },
                    )
                return Bpv7Parser.serialize(fragBundle)
            }

            // Binary search for the largest payload slice [1..remaining] whose serialized bundle fits <= maxBundleSize.
            val remaining = payloadBytes.size - cursor
            val minCandidate = buildCandidate(1)
            require(minCandidate.size <= maxBundleSize) {
                "maxBundleSize ($maxBundleSize B) is too small to fit even a 1-byte BPv7 fragment (${minCandidate.size}B)"
            }

            var low = 1
            var high = remaining
            var bestBytes = minCandidate
            var bestLen = 1

            while (low <= high) {
                val mid = (low + high) ushr 1
                val candidate = buildCandidate(mid)
                if (candidate.size <= maxBundleSize) {
                    bestLen = mid
                    bestBytes = candidate
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }

            fragments.add(bestBytes)
            cursor += bestLen
            fragmentIndex++
        }

        return fragments
    }

    /**
     * Attempts to reassemble [fragments] into a contiguous payload of [totalLength] octets.
     * Returns the complete payload when every byte in `[0, totalLength)` is covered, or `null` otherwise.
     */
    fun reassembleFragments(
        fragments: List<FragmentSlice>,
        totalLength: Long,
    ): ByteArray? {
        if (totalLength <= 0L || totalLength > Int.MAX_VALUE.toLong() || fragments.isEmpty()) {
            return null
        }
        val total = totalLength.toInt()
        val sorted =
            fragments
                .filter { it.offset >= 0L && it.data.isNotEmpty() && it.offset < totalLength }
                .sortedBy { it.offset }

        var coveredUntil = 0
        for (slice in sorted) {
            val start = slice.offset.toInt()
            if (start > coveredUntil) {
                return null
            }
            val end = minOf(total, start + slice.data.size)
            if (end > coveredUntil) {
                coveredUntil = end
            }
            if (coveredUntil >= total) break
        }
        if (coveredUntil < total) {
            return null
        }

        val output = ByteArray(total)
        for (slice in sorted) {
            val start = slice.offset.toInt()
            val copyLen = minOf(slice.data.size, total - start)
            if (copyLen > 0) {
                System.arraycopy(slice.data, 0, output, start, copyLen)
            }
        }
        return output
    }
}

private fun Long.mustReplicate(): Boolean = (this and MeshBlocks.BLOCK_FLAG_MUST_REPLICATE) != 0L
