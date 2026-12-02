package dev.talkie.watch

/** IMA ADPCM encoder/decoder. Each packet carries its predictor and step index. */
internal object ImaAdpcm {
    private val stepTable = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
        34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544,
        598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707,
        1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
        5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635,
        13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    private val indexTable = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)
    private val maxStepIndex = stepTable.lastIndex
    private const val HEADER_SIZE = 4 // little-endian predictor, step index, reserved
    private const val SIGN_BIT = 8

    private var encoderIndex = 0

    @Synchronized
    fun encode(samples: ShortArray): ByteArray {
        require(samples.isNotEmpty()) { "Audio frame cannot be empty" }

        var predictor = samples[0].toInt()
        var index = encoderIndex.coerceIn(0, maxStepIndex)
        val output = ByteArray(HEADER_SIZE + samples.size / 2)
        output[0] = (predictor and 0xff).toByte()
        output[1] = ((predictor shr 8) and 0xff).toByte()
        output[2] = index.toByte()
        output[3] = 0

        var outputOffset = HEADER_SIZE
        var pendingNibble = -1
        for (sampleIndex in 1 until samples.size) {
            val sample = samples[sampleIndex].toInt()
            val step = stepTable[index]
            var difference = sample - predictor
            var nibble = 0
            if (difference < 0) {
                nibble = SIGN_BIT
                difference = -difference
            }

            var reconstructedDifference = step shr 3
            if (difference >= step) {
                nibble = nibble or 4
                difference -= step
                reconstructedDifference += step
            }
            if (difference >= (step shr 1)) {
                nibble = nibble or 2
                difference -= step shr 1
                reconstructedDifference += step shr 1
            }
            if (difference >= (step shr 2)) {
                nibble = nibble or 1
                reconstructedDifference += step shr 2
            }

            predictor = applyDifference(predictor, nibble, reconstructedDifference)
            index = nextIndex(index, nibble)
            if (pendingNibble < 0) {
                pendingNibble = nibble
            } else {
                output[outputOffset++] = (pendingNibble or (nibble shl 4)).toByte()
                pendingNibble = -1
            }
        }

        if (pendingNibble >= 0) {
            output[outputOffset] = pendingNibble.toByte()
        }
        encoderIndex = index
        return output
    }

    fun decode(packet: ByteArray, sampleCount: Int): ShortArray? {
        if (packet.size < HEADER_SIZE || sampleCount <= 0) return null

        var predictor = ((packet[1].toInt() shl 8) or (packet[0].toInt() and 0xff)).toShort().toInt()
        var index = (packet[2].toInt() and 0xff).coerceIn(0, maxStepIndex)
        val output = ShortArray(sampleCount)
        output[0] = predictor.toShort()

        for (sampleIndex in 1 until sampleCount) {
            val nibbleIndex = sampleIndex - 1
            val byteIndex = HEADER_SIZE + nibbleIndex / 2
            if (byteIndex >= packet.size) return null
            val packed = packet[byteIndex].toInt() and 0xff
            val nibble = if ((nibbleIndex and 1) == 0) packed and 0x0f else (packed shr 4) and 0x0f
            val step = stepTable[index]

            var difference = step shr 3
            if ((nibble and 4) != 0) difference += step
            if ((nibble and 2) != 0) difference += step shr 1
            if ((nibble and 1) != 0) difference += step shr 2

            predictor = applyDifference(predictor, nibble, difference)
            index = nextIndex(index, nibble)
            output[sampleIndex] = predictor.toShort()
        }
        return output
    }

    private fun applyDifference(predictor: Int, nibble: Int, difference: Int): Int {
        val next = if ((nibble and SIGN_BIT) != 0) predictor - difference else predictor + difference
        return next.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
    }

    private fun nextIndex(index: Int, nibble: Int): Int = (index + indexTable[nibble]).coerceIn(0, maxStepIndex)
}
