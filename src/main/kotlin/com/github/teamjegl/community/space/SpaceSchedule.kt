package com.github.teamjegl.community.space

import com.github.teamjegl.community.CommunitySettings
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

@Service
class SpaceSchedule(
    settings: CommunitySettings,
    private val spaces: SpaceStore,
    private val transitions: StatusTransitions,
) {
    private val system = ActorContext.system(settings.systemPrincipalId)

    /** Starts scheduled spaces and closes temporary ones whose time has come. Returns how many it moved. */
    @Transactional
    fun advance(now: Instant): Int {
        val due = spaces.lockDue(now, BATCH_SIZE)
        due.mapNotNull(spaces::find).forEach { (space) ->
            val ended = space.temporary && space.scheduledEndAt?.let { it <= now } == true
            val target = if (ended) SpaceStatus.CLOSED else SpaceStatus.ACTIVE
            val reason = if (ended) StatusReason.SCHEDULE_ENDED else StatusReason.SCHEDULE_STARTED
            transitions.move(space, target, StatusCause(reason, system), now)
        }
        return due.size
    }

    private companion object {
        const val BATCH_SIZE = 50
    }
}

@Component
@ConditionalOnProperty("community.schedule.enabled", havingValue = "true", matchIfMissing = true)
class SpaceScheduleJob(
    private val schedule: SpaceSchedule,
) {
    @Scheduled(fixedDelayString = "\${community.schedule.delay-ms:5000}")
    fun run() {
        while (schedule.advance(currentTime()) > 0) {
            // Continue until no space is due.
        }
    }
}
