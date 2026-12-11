import jenkins.model.*
import hudson.model.*
import jenkins.model.Jenkins
import hudson.model.listeners.RunListener
import org.jenkinsci.plugins.workflow.job.WorkflowRun
import com.sun.jna.Library
import com.sun.jna.Native
import java.lang.reflect.Field
import java.util.logging.Logger

def jobName = "global/update-all-ci-tools/main"
// Get the multi-branch pipeline job
def multibranchJob = Jenkins.instance.getItemByFullName(jobName)

if (multibranchJob) {
  multibranchJob.scheduleBuild2(0)
}

class LockCleanupListener extends RunListener<WorkflowRun> {
    private static final Logger LOGGER = Logger.getLogger('LockCleanupListener')

    // --- ROLLOUT CONTROLS ---
    boolean dryRun = true
    List<String> allowedPrefixes = ['lock/'] // Empty list [] = enabled for ALL jobs
    boolean enabled = true

    @Override
    void onFinalized(WorkflowRun run) {
        try {
            if (!enabled || run == null) return

            // Limit scope of tracked projects
            if (!allowedPrefixes.isEmpty()) {
                String jobFullName = run.parent?.fullName ?: ''
                if (!allowedPrefixes.any { prefix -> jobFullName.startsWith(prefix) }) {
                    return
                }
            }

            def actions = run.allActions.findAll { it?.getClass()?.simpleName == 'LockStateAction' }
            if (!actions) return

            for (def lockState : actions) {
                cleanupSingleAction(run, lockState)
            }
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[LockCleanup] Unexpected error inspecting ${run}: ${t.message}", t)
        }
    }

    private void cleanupSingleAction(WorkflowRun run, Object lockState) {
        Field locksField = lockState.getClass().declaredFields.find { it.name == 'activeLocks' }
        if (locksField == null) return
        locksField.setAccessible(true)

        Map activeLocks = (Map) locksField.get(lockState)
        if (!activeLocks) return

        Map snapshot
        // Mutex on the activeLocks field, in case of concurrent access
        synchronized (activeLocks) {
            if (activeLocks.isEmpty()) return
            snapshot = new LinkedHashMap(activeLocks)
            if (!dryRun) {
                // Claim entries atomically under the same lock 
                activeLocks.clear()
            }
        }

        LOGGER.warning("[LockCleanup] ${dryRun ? '[DRY-RUN] ' : ''}Build ${run.fullDisplayName} left ${snapshot.size()} lock(s) held")

        for (Map.Entry entry : snapshot.entrySet()) {
            def key = entry.key
            Map meta = (entry.value instanceof Map) ? (entry.value as Map) : [:]
            int fd = (meta.containsKey('fd') ? meta.fd : key) as int

            // 4. Hard safety floor: never touch stdin/stdout/stderr or already-invalidated fds
            if (fd <= 2) {
                LOGGER.warning("[LockCleanup] Skipping invalid fd=${fd} (key=${key}) on ${run.fullDisplayName}")
                continue
            }

            if (dryRun) {
                LOGGER.info("[LockCleanup] [DRY-RUN] Would unlock & close ${meta.name} (fd=${fd}, stage=${meta.stage}) for ${run.fullDisplayName}")
                continue
            }

            try {
                int unlockRc = JNAFlock.INSTANCE.flock(fd, 8) // 8 = LOCK_UN
                if (unlockRc != 0) {
                    LOGGER.warning("[LockCleanup] flock(LOCK_UN) failed on ${meta.name} fd=${fd}: errno=${Native.getLastError()}")
                }
                int closeRc = JNAFlock.INSTANCE.close(fd)
                if (closeRc == 0) {
                    LOGGER.info("[LockCleanup] Released ${meta.name} (fd=${fd}, stage=${meta.stage}) for ${run.fullDisplayName}")
                } else {
                    LOGGER.warning("[LockCleanup] close(${fd}) failed on ${meta.name}: errno=${Native.getLastError()}")
                }
            } catch (Throwable t) {
                LOGGER.log(Level.SEVERE, "[LockCleanup] JNA failure on fd=${fd} for ${run.fullDisplayName}", t)
            }
        }
    }
}

// Idempotent registration: remove any older LockCleanupListener first
def extList = Jenkins.get().getExtensionList(RunListener)
extList.findAll { it.getClass().simpleName == 'LockCleanupListener' }.each { old ->
    extList.remove(old)
    println "[LockCleanup] Unregistered previous instance: ${old}"
}

def listener = new LockCleanupListener()
extList.add(listener)
println "[LockCleanup] Registered (enabled=${listener.enabled}, dryRun=${listener.dryRun}, allowedPrefixes=${listener.allowedPrefixes})"