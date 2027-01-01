package com.rabbitc.hanbao.core.data

import com.rabbitc.hanbao.core.relation.RelationProfile
import com.rabbitc.hanbao.ui.avatar.Gender
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.random.Random

/**
 * 头像归一化：把 `avatarUri` 按性别映射到 5 张 PNG 预设（男 `m1/m2`、女 `f1/f2`、中性 `bunny`）。
 *
 * 当前发布版本从 schema v1 起算，不再由 Room 迁移调用；纯函数口径保留供单测参考。
 *
 * 口径：
 * - **按性别分组**：角色档案里明确设了性别就按它；没设就用旧头像 key 的前缀
 *   （`m`→男、`f`→女，其余→中性）推断——和 `Gender.fromAvatar` 同一套规则。
 *   男只在 `m1/m2` 里选，女只在 `f1/f2` 里选，中性 / 秘密 / 自定义都是 `bunny`。
 * - **随机但稳定**：以角色 id 作种子，同一角色每次算出的结果一致（迁移幂等），
 *   不同角色又散得开，不会全员挤成同一张。
 * - **不碰用户自己的图**：`file:` 开头的裁剪图、分享导入的绝对路径 / `content:`
 *   一律原样保留——那是用户挑的，替他换掉就丢了。
 * - 空引用（`null` / `""`）也分配一张：既然是给存量用户补头像，就别留空。
 */
object AvatarMigrator {

    // ---- 预设池与解析配置 ----
    private val json = Json { ignoreUnknownKeys = true }

    private val MALE_KEYS = listOf("m1", "m2")
    private val FEMALE_KEYS = listOf("f1", "f2")
    private const val NEUTRAL_KEY = "bunny"

    // ---- 迁移决策入口 ----
    /**
     * 算出一条角色记录迁移后该用的头像 key。
     *
     * [avatarRef] 旧头像引用，[personalityJson] 角色档案 JSON，[companionId] 角色 id。
     * 返回 `null` 表示**不需要迁移**（用户自定义图片）。抽成纯函数便于 JVM 单测。
     */
    fun plan(avatarRef: String?, personalityJson: String, companionId: Long): String? {
        val ref = avatarRef?.trim().orEmpty()
        if (isUserImage(ref)) return null

        val gender = resolveGender(ref, personalityJson)
        val pool = when (gender) {
            Gender.MALE -> MALE_KEYS
            Gender.FEMALE -> FEMALE_KEYS
            // 秘密 / 自定义 / 推断不出：不替角色假定性别，统一给中性兔子
            Gender.CUSTOM, Gender.SECRET -> listOf(NEUTRAL_KEY)
        }
        return pool[Random(companionId).nextInt(pool.size)]
    }

    // ---- 用户图片与性别判定 ----
    /** 用户自己上传 / 分享导入的图片，不是预设 key，迁移不能动。 */
    private fun isUserImage(ref: String): Boolean =
        ref.startsWith("file:", ignoreCase = true) ||
            ref.startsWith("content:", ignoreCase = true) ||
            ref.startsWith("/") ||
            ref.contains('/')

    /**
     * 性别口径：档案里明确写了就用档案（MALE / FEMALE 才作数，CUSTOM / SECRET
     * 交给中性池）；没写则按旧头像 key 前缀推断，和 `Gender.fromAvatar` 一致。
     */
    private fun resolveGender(ref: String, personalityJson: String): Gender {
        val raw = runCatching {
            (json.parseToJsonElement(personalityJson) as? JsonObject)
                ?.get(RelationProfile.KEY_COMPANION_GENDER)
                ?.jsonPrimitive?.content
        }.getOrNull().orEmpty()

        // 档案里写了性别（含 SECRET / CUSTOM）就是用户明确的选择，照它办，
        // 别再拿旧头像前缀去覆盖——秘密 / 自定义按中性处理。
        // 只有压根没存过这个键的老数据，才回退到前缀推断。
        if (raw.isNotBlank()) return Gender.fromKey(raw)
        return Gender.fromAvatar(ref)
    }
}
