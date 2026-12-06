package io.lanread.app.sync

import io.lanread.app.data.SourceEntity

/**
 * L2-5：书源的「删除」与「重新加回来」撞车时的自动裁决。
 *
 * ## 问题从哪来
 *
 * 书有 `addedAt`，重新加入书架就等于换了具身体，[TombstoneRules.isBookDeleted] 一比就知道
 * 「这个比墓碑晚，是删除之后的新生命」。书源没有这个时间戳（`SourceEntity` 只有 url/name/…），
 * 于是「删掉书源 30 天内在同一台设备又加回同一个 url」会被自己的墓碑再删一次 ——
 * 用户看到的是「加回来秒消失」，而且删的正是他自己刚加的东西。
 *
 * 靠缩短 TTL 只能把问题往后推 30 天，不能解决。这里用一条**可以证伪**的规则：
 *
 * > 墓碑是本机写的，而本机现在库里又有这个 url ⇒ 用户在本机把它加回来了。
 *
 * 为什么这条推理成立：本地的源只可能来自三个地方 ——
 * 1. 用户在导入/新建（本机动作，用户意愿明确）；
 * 2. 云端合并进来（对方设备重加过，对方那里本应已经翻成恢复记录；即使是老版本没翻，
 *    也说明「有人要它活着」）；
 * 3. 一直没删过（那本地就不会有墓碑）。
 * 三条路径都指向「它应该存在」，没有一条能得出「应该再删一次」。
 *
 * ## 为什么只认本机写的墓碑
 *
 * 别台设备的墓碑与本机库里的内容构成的是**真正的分歧**（那边删、这边有），
 * 这和 L2-4「删除 vs 阅读进度」是同一类问题，该交给用户裁决，而不是自动站边。
 * 自动恢复别台设备的删除，会让「A 删了、B 从没同步过且还留着」变成「A 的删除永远不生效」，
 * 那等于取消墓碑机制本身。所以这里的自动恢复严格限定在 `device == 本机`。
 *
 * 旧数据可能没有 `device`（早期手写导出），此时按「不是本机」处理 —— 保守。
 */
internal object SourceResurrectGuard {

    /**
     * @param sources 本轮合并后本地将要落库的源。
     * @param tombstones 本轮生效的墓碑集合（本地 + 云端合并之后）。
     * @param device 本机设备标识；为空时不做任何推断（不知道自己是谁就不要猜）。
     * @return 需要翻成「恢复」的书源 url 集合；无变化返回空集。
     */
    fun detect(
        sources: Collection<SourceEntity>,
        tombstones: TombstoneSet,
        device: String,
    ): Set<String> {
        if (sources.isEmpty() || tombstones.isEmpty || device.isBlank()) return emptySet()
        val hits = LinkedHashSet<String>()
        for (source in sources) {
            val url = source.url.trim()
            if (url.isEmpty()) continue
            val key = TombstoneRules.sourceKey(url)
            val t = tombstones.tombstoneOf(TombstoneKind.SOURCE, key) ?: continue
            if (t.restored) continue
            if (t.device != device) continue
            hits.add(url)
        }
        return hits
    }
}
