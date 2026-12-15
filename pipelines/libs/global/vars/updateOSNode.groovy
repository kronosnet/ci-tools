// Update BaseOS on one node
//
// This needs to be in the global lib so it can be run from
// a parallel Map

// Determine CITHOME based on CITBRANCH
// For non-main branches, checkout ci-tools to workspace
// Based on `ci-wrap` logic
def setupCITHOME() {
    def cithome = env.HOME + '/ci-tools'
    def citbranch = env.CITBRANCH ?: 'main'
    def workspace = env.WORKSPACE ?: error("WORKSPACE not set by Jenkins")

    if (citbranch != 'main') {
        cithome = workspace + '/ci-tools'

        echo "Using CITBRANCH: ${citbranch}"
        echo "Using WORKSPACE: ${workspace}"
        echo "Using CITHOME: ${cithome}"

        // Use Jenkins lock to prevent concurrent checkout conflicts
        lock('ci-tools-checkout') {
            sh """
                rm -rf ${cithome}
                echo "Copy HOME/ci-tools to WORKSPACE"
                cp -rp \$HOME/ci-tools ${workspace}/
                echo "Updating WORKSPACE copy of ci-tools"
                cd ${cithome}
                git pull
                echo "Switching WORKSPACE/ci-tools to ${citbranch}"
                git checkout ${citbranch}
                cd - > /dev/null
            """
        }
    }

    return cithome
}

def update_node(String realNode, Map info)
{
    println("Running updateOSNode on ${realNode}")

    node('built-in') {
	cleanWs(disableDeferredWipeout: true, deleteDirs: true)
	mark_node_offline(realNode)

	try {
	    runWithArtifacts(info, "update_${realNode}.log", {
		info['stages_run']++;

		def localinfo = getNodeProperties(realNode)
		def exports = getShellVariables(localinfo)
		def cithome = setupCITHOME()

		// Generate dynamic inventory
		def norebootNodes = getLabelledNodes('noreboot')
		def inventoryLine = realNode
		if (realNode in norebootNodes) {
			inventoryLine += " reboot_after_update=false"
		}
		def inventoryContent = "[${info['packager']}]\n${inventoryLine}\n"
		def inventoryPath = "${env.WORKSPACE}/ansible-inventory-${info['packager']}-${env.BUILD_ID}.ini"
		writeFile file: inventoryPath, text: inventoryContent

		sh """
		 cat ${inventoryPath}
		 cd ${cithome}/ansible/
		 ${exports} ansible-playbook -v update.yml -i ${inventoryPath} --limit ${realNode} --check --diff
		"""

	    })
	}
	// Catch any exceptions and record them
	catch (e) {
	    info['stages_fail'] += 1
	    info['stages_fail_nodes'] += "${realNode} "
	    catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE') {
		shNoTrace("exit 1", "Marking this stage as a failure")
	    }
	}
    }

    reconnect_node(realNode)
}

def call(String realNode, Map info)
{
    update_node(realNode, info)
}

def mark_node_offline(String nodeName)
{
    for (aSlave in hudson.model.Hudson.instance.slaves) {
	def computer = aSlave.getComputer();
	if (computer.name == nodeName) {
	    println("Mark node ${nodeName} offline")
	    def offline_cause = new hudson.slaves.OfflineCause.UserCause(User.current(), "offline to update the node")
	    computer.setTemporaryOfflineCause(offline_cause)
	    println("Waiting for node ${nodeName} to be offline")
	    computer.waitUntilOffline()
	    println("${nodeName} is now offline")
	    while (computer.countBusy() != 0) {
		println("Waiting 300 seconds for node ${nodeName} to be idle")
		sleep(300)
	    }
	    println("${nodeName} is idle")
	}
    }
}

def reconnect_node(String nodeName)
{
    for (aSlave in hudson.model.Hudson.instance.slaves) {
	def computer = aSlave.getComputer();
	if (computer.name == nodeName) {
	    println("Checking if node ${nodeName} is idle")
	    while (!computer.isIdle()) {
		println("Waiting 60 seconds for node ${nodeName} to be idle")
		sleep(60)
	    }
	    println("Node ${nodeName} is idle")
	    println("Disconnecting ${nodeName}")
	    def offline_cause = new hudson.slaves.OfflineCause.UserCause(User.current(), "Disconnecting node")
	    computer.disconnect(offline_cause)
	    while (computer.isConnected()) {
		println("Waiting 1 second for node ${nodeName} to be disconnected")
		sleep(1)
	    }
	    println("Connecting ${nodeName}")
	    computer.connect(true)
	    while (!computer.isConnected()) {
		println("Waiting 10 seconds for node ${nodeName} to be connected")
		sleep(10)
	    }
	    println("Mark node ${nodeName} online")
	    computer.setTemporaryOfflineCause(null)
	    println("Waiting for node ${nodeName} to be online")
	    computer.waitUntilOnline()
	    println("${nodeName} is now online")
	}
    }
}
