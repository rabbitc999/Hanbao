package com.rabbitc.hanbao.core.voice

/**
 * 本地 Kokoro 语音合成的中文音色目录。
 *
 * 音色 id 与角色档案 `personalityJson.mouthVoice` 共用同一字段，写在这里的值
 * 与在线服务商音色 id 互不冲突；sid 对应 `model.int8.onnx` 的音色序号，
 * 只暴露中文 8 个（4 女 4 男），不暴露英文音色（sid 0 到 44）。
 */
object KokoroVoices {

    // ---- 音色目录 ----
    /** 单个中文音色：存储 id、显示名与模型里的音色序号。 */
    data class KokoroVoice(
        val id: String,
        val label: String,
        val sid: Int,
    )

    /** 默认音色存储 id。 */
    const val DEFAULT_ID = "zf_xiaoxiao"

    /** 默认音色序号；未知或空音色一律回退到这里。 */
    const val DEFAULT_SID = 47

    /** 全部中文音色，顺序与模型元数据 speaker_names 的 45 到 52 对应。 */
    val VOICES: List<KokoroVoice> = listOf(
        KokoroVoice("zf_xiaobei", "晓蓓（女）", 45),
        KokoroVoice("zf_xiaoni", "晓妮（女）", 46),
        KokoroVoice("zf_xiaoxiao", "晓晓（女）", 47),
        KokoroVoice("zf_xiaoyi", "晓伊（女）", 48),
        KokoroVoice("zm_yunjian", "云健（男）", 49),
        KokoroVoice("zm_yunxi", "云希（男）", 50),
        KokoroVoice("zm_yunxia", "云夏（男）", 51),
        KokoroVoice("zm_yunyang", "云扬（男）", 52),
    )

    // ---- 查表与序号校正 ----
    /** 按存储 id 查音色；未知 id 返回 null。 */
    fun find(id: String?): KokoroVoice? = VOICES.firstOrNull { it.id == id }

    /** 存储 id 转模型音色序号；未知、空串或英文音色 id 都回退默认音色。 */
    fun sidOf(id: String?): Int = find(id)?.sid ?: DEFAULT_SID

    /**
     * 按模型实际音色数量校正序号，避免模型变更导致原生层越界。
     *
     * 序号在范围内直接返回；否则默认音色可用时回退 47，再不行退到最后一个可用音色。
     */
    fun clampSid(sid: Int, speakerCount: Int): Int {
        if (speakerCount <= 0) return DEFAULT_SID
        if (sid in 0 until speakerCount) return sid
        if (DEFAULT_SID in 0 until speakerCount) return DEFAULT_SID
        return (speakerCount - 1).coerceAtLeast(0)
    }
}
