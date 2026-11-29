package net.malusic.daclans

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.event.PacketListenerAbstract
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.protocol.entity.data.EntityData
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.malusic.daclans.util.TimeFormat
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.scheduler.BukkitTask
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.ceil

class WarManager(private val plugin: DaClans) {

    class War(val caller: UUID, val victim: UUID, val callerName: String, val victimName: String) {
        var active = false
        var sideA: Set<UUID> = setOf(caller)
        var sideB: Set<UUID> = setOf(victim)
        var killsA = 0
        var killsB = 0
        var task: BukkitTask? = null
        val created = System.currentTimeMillis()
        var startsAt = 0L
        var endsAt = 0L
        val bar: BossBar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.RED, BossBar.Overlay.PROGRESS)
        val barViewers = mutableSetOf<UUID>()
    }

    private val wars = CopyOnWriteArrayList<War>()
    private val ticker = plugin.server.scheduler.runTaskTimer(plugin, Runnable { tick() }, 20L, 20L)

    private val glowListener = object : PacketListenerAbstract() {
        override fun onPacketSend(event: PacketSendEvent) {
            if (event.packetType != PacketType.Play.Server.ENTITY_METADATA) return
            val wrapper = WrapperPlayServerEntityMetadata(event)
            val target = Bukkit.getOnlinePlayers().firstOrNull { it.entityId == wrapper.entityId } ?: return
            val viewerClan = plugin.clans.ofPlayer(event.user.uuid)?.id ?: return
            val targetClan = plugin.clans.ofPlayer(target.uniqueId)?.id ?: return
            if (!rivals(viewerClan, targetClan)) return
            wrapper.setEntityMetadata(wrapper.entityMetadata.map { data ->
                if (data.index == 0 && data.type == EntityDataTypes.BYTE)
                    EntityData(0, EntityDataTypes.BYTE, ((data.value as Byte).toInt() or 0x40).toByte())
                else data
            })
        }
    }

    init {
        PacketEvents.getAPI().eventManager.registerListener(glowListener)
    }

    private val killsToWin get() = plugin.config.getInt("wars.kills", 100).coerceAtLeast(1)
    private val allowAlly get() = plugin.config.getBoolean("wars.allowally", true)
    private val threshold get() = plugin.config.getInt("wars.threshold", 10)
    private val delayMs get() = TimeFormat.parse(plugin.config.getString("wars.time"), 300_000L)
    private val limitMs get() = TimeFormat.parse(plugin.config.getString("wars.limit"), 5_400_000L)
    private val bossbarOn get() = plugin.config.getBoolean("wars.bossbar.enabled", true)
    private val actionbarOn get() = plugin.config.getBoolean("wars.actionbar.enabled", true)
    private val barColor get() = plugin.config.getString("wars.bossbar.color")
        ?.let { runCatching { BossBar.Color.valueOf(it.uppercase()) }.getOrNull() } ?: BossBar.Color.RED
    private val glowColor get() =plugin.config.getString("wars.glow")?.let { NamedTextColor.NAMES.value(it.lowercase()) }

    fun activeCount(): Int = wars.count { it.active }

    fun inWar(clanId: UUID): Boolean = wars.any { it.active && (clanId in it.sideA || clanId in it.sideB) }

    fun shutdown() {
        ticker.cancel()
        PacketEvents.getAPI().eventManager.unregisterListener(glowListener)
        wars.forEach { it.task?.cancel(); hideBar(it) }
        wars.clear()
    }

    private fun busy(id: UUID): Boolean =
        wars.any { it.caller == id || it.victim == id || (it.active && (id in it.sideA || id in it.sideB)) }

    private fun side(clan: Clan): Set<UUID> = if (allowAlly) clan.allies + clan.id else setOf(clan.id)

    private fun broadcast(ids: Collection<UUID>, key: String, vararg values: Pair<String, String>) {
        ids.forEach { id -> plugin.clans.get(id)?.let { plugin.messages.clan(it, key, *values) } }
    }

    private fun onlinePlayers(clanIds: Set<UUID>): List<Player> =
        clanIds.flatMap { plugin.clans.get(it)?.members?.keys.orEmpty() }.mapNotNull { Bukkit.getPlayer(it) }

    private fun flags(target: Player, glow: Boolean): Byte {
        var f = 0
        if (target.fireTicks > 0) f = f or 0x01
        if (target.isSneaking) f = f or 0x02
        if (target.isSprinting) f = f or 0x08
        if (target.isInvisible) f = f or 0x20
        if (glow) f = f or 0x40
        return f.toByte()
    }

    private fun sendTeam(viewer: Player, mode: WrapperPlayServerTeams.TeamMode, names: Collection<String>, color: NamedTextColor?) {
        val info = color?.let {
            WrapperPlayServerTeams.ScoreBoardTeamInfo(
                Component.empty(), null, null,
                WrapperPlayServerTeams.NameTagVisibility.ALWAYS,
                WrapperPlayServerTeams.CollisionRule.ALWAYS,
                it,
                WrapperPlayServerTeams.OptionData.NONE
            )
        }
        PacketEvents.getAPI().playerManager.sendPacket(viewer, WrapperPlayServerTeams(WAR_TEAM, mode, info, names))
    }

    private fun sendGlow(viewer: Player, target: Player, glow: Boolean) {
        val data = EntityData(0, EntityDataTypes.BYTE, flags(target, glow))
        PacketEvents.getAPI().playerManager.sendPacket(viewer, WrapperPlayServerEntityMetadata(target.entityId, listOf(data)))
    }

    private fun applyGlow(viewerIds: Set<UUID>, enemyIds: Set<UUID>, on: Boolean) {
        val color = glowColor ?: return
        val enemies = onlinePlayers(enemyIds)
        val names = enemies.map { it.name }
        onlinePlayers(viewerIds).forEach { viewer ->
            sendTeam(viewer, WrapperPlayServerTeams.TeamMode.REMOVE, emptyList(), null)
            if (on) {
                sendTeam(viewer, WrapperPlayServerTeams.TeamMode.CREATE, names, color)
                enemies.forEach { sendGlow(viewer, it, true) }
            } else {
                enemies.forEach { sendGlow(viewer, it, false) }
            }
        }
    }

    fun onJoin(player: Player) {
        val clan = plugin.clans.ofPlayer(player.uniqueId) ?: return
        val war = wars.firstOrNull { it.active && (clan.id in it.sideA || clan.id in it.sideB) } ?: return
        plugin.server.scheduler.runTaskLater(plugin, Runnable {
            applyGlow(war.sideA, war.sideB, true)
            applyGlow(war.sideB, war.sideA, true)
        }, 20L)
    }

    fun call(player: Player, clan: Clan, other: Clan) {
        when {
            other.id == clan.id -> plugin.messages.send(player, "invalid-target")
            minOf(clan.members.size, other.members.size) < threshold ->
                plugin.messages.send(player, "war-too-small", "threshold" to threshold.toString())
            busy(clan.id) || busy(other.id) -> plugin.messages.send(player, "war-busy")
            else -> {
                val war = War(clan.id, other.id, clan.name, other.name)
                wars += war
                war.startsAt = System.currentTimeMillis() + delayMs
                val minutes = ceil(delayMs / 60_000.0).toInt().toString()
                broadcast(side(clan) + side(other), "war-called", "clan" to clan.name, "victim" to other.name, "time" to minutes)
                war.task = plugin.server.scheduler.runTaskLater(plugin, Runnable { start(war) }, delayMs / 50L)
            }
        }
    }

    fun resign(player: Player, clan: Clan) {
        val war = wars.firstOrNull { it.caller == clan.id || it.victim == clan.id }
        if (war == null) {
            plugin.messages.send(player, "war-none")
            return
        }
        finish(war, if (war.caller == clan.id) war.victim else war.caller, "war-resigned", clan.name)
    }

    fun onKill(killer: UUID, victim: UUID) {
        val war = wars.firstOrNull {
            it.active && ((killer in it.sideA && victim in it.sideB) || (killer in it.sideB && victim in it.sideA))
        } ?: return
        if (killer in war.sideA) war.killsA++ else war.killsB++
        when {
            war.killsA >= killsToWin -> finish(war, war.caller, "war-won")
            war.killsB >= killsToWin -> finish(war, war.victim, "war-won")
        }
    }

    private fun start(war: War) {
        val a = plugin.clans.get(war.caller)
        val b = plugin.clans.get(war.victim)
        if (a == null || b == null) {
            wars -= war
            return
        }
        val shared = side(a).intersect(side(b))
        war.sideA = side(a) - shared + a.id
        war.sideB = side(b) - shared + b.id
        war.active = true
        hideBar(war)
        war.endsAt = System.currentTimeMillis() + limitMs
        broadcast(war.sideA + war.sideB, "war-initiated")
        applyGlow(war.sideA, war.sideB, true)
        applyGlow(war.sideB, war.sideA, true)
        war.task = plugin.server.scheduler.runTaskLater(plugin, Runnable { timeout(war) }, limitMs / 50L)
    }

    private fun timeout(war: War) {
        val winner = when {
            war.killsA > war.killsB -> war.caller
            war.killsB > war.killsA -> war.victim
            else -> null
        }
        finish(war, winner, if (winner == null) "war-draw" else "war-won")
    }

    private fun finish(war: War, winner: UUID?, key: String, resigner: String = "") {
        war.task?.cancel()
        wars -= war
        hideBar(war)
        if (war.active) {
            applyGlow(war.sideA, war.sideB, false)
            applyGlow(war.sideB, war.sideA, false)
        }
        val winnerName = when (winner) {
            war.caller -> war.callerName
            war.victim -> war.victimName
            else -> ""
        }
        val loserName = if (winner == war.caller) war.victimName else war.callerName
        val targets = if (war.active) war.sideA + war.sideB else setOf(war.caller, war.victim)
        broadcast(
            targets, key,
            "clan" to war.callerName, "victim" to war.victimName,
            "winner" to winnerName, "loser" to loserName, "resigner" to resigner
        )
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        wars.forEach {
            if (it.active) {
                if (actionbarOn) showScore(it, now)
            } else if (bossbarOn) showBar(it, now)
        }
    }

    private fun showBar(war: War, now: Long) {
        val a = plugin.clans.get(war.caller) ?: return
        val b = plugin.clans.get(war.victim) ?: return
        val viewers = onlinePlayers(side(a) + side(b))
        val remaining = (war.startsAt - now).coerceAtLeast(0L)
        val total = (war.startsAt - war.created).coerceAtLeast(1L)
        war.bar.name(
            plugin.messages.component("war-bar", "clan" to war.callerName, "victim" to war.victimName, "time" to TimeFormat.clock(remaining))
                ?: Component.empty()
        )
        war.bar.color(barColor)
        war.bar.progress((remaining.toFloat() / total).coerceIn(0f, 1f))
        val ids = viewers.map { it.uniqueId }.toSet()
        (war.barViewers - ids).forEach { Bukkit.getPlayer(it)?.hideBossBar(war.bar) }
        viewers.forEach { it.showBossBar(war.bar) }
        war.barViewers.clear()
        war.barViewers += ids
    }

    private fun showScore(war: War, now: Long) {
        val left = TimeFormat.clock((war.endsAt - now).coerceAtLeast(0L))
        val needed = killsToWin.toString()
        fun send(ids: Set<UUID>, own: Int, enemy: Int) {
            val line = plugin.messages.component(
                "war-score", "own" to own.toString(), "enemy" to enemy.toString(), "needed" to needed, "time" to left
            ) ?: return
            onlinePlayers(ids).forEach { it.sendActionBar(line) }
        }
        send(war.sideA, war.killsA, war.killsB)
        send(war.sideB, war.killsB, war.killsA)
    }

    private fun hideBar(war: War) {
        war.barViewers.forEach { Bukkit.getPlayer(it)?.hideBossBar(war.bar) }
        war.barViewers.clear()
    }

    private fun rivals(a: UUID, b: UUID): Boolean =
        wars.any { it.active && ((a in it.sideA && b in it.sideB) || (a in it.sideB && b in it.sideA)) }

    companion object {
        private const val WAR_TEAM = "daclans_war"
    }
}