import groovy.transform.Field
import org.jenkinsci.plugins.pipeline.modeldefinition.Utils

def integrationTestX86(Map target = [:]) {
	def srcBuild = target.artifact_buildtype ?: target.buildtype

	stepWipeWs(target.workspace, target.manifest_path)

	if (('SUCCESS' != currentBuild.currentResult) && ("" != target.hsm_serial)) {
		echo "Skipping integration test as current build result is '${currentBuild.currentResult}' and SC-HSM is to be used"
		Utils.markStageSkippedForConditional(STAGE_NAME)
		return
	}

	step ([$class: 'CopyArtifact',
		projectName: env.JOB_NAME,
		selector: target.selector,
		filter: "out-${srcBuild}/**/gyroidosimage.tar.zst, ${target.source_tarball}",
		flatten: true]);


	dir("${target.workspace}/test_certificates") {
		step ([$class: 'CopyArtifact',
			projectName: env.JOB_NAME,
			selector: target.selector,
			filter: "out-${srcBuild}/test_certificates/**",
			flatten: true]);
	}
	sh "ls -al ${target.workspace}/test_certificates"

	dir("${target.workspace}/kernel") {
		step ([$class: 'CopyArtifact',
			projectName: env.JOB_NAME,
			selector: target.selector,
			filter: "out-${srcBuild}/**/cml_updates/kernel-*.tar",
			flatten: true]);
		sh label: "Extract kernel update", script: 'tar -xf kernel-*.tar && rm -f kernel-*.tar'
	}
	sh "ls -al ${target.workspace}/kernel"

	def artifact_build_no = utilGetArtifactBuildNo(workspace: target.workspace, selector: target.selector)

	echo "Using artifacts of build number determined by selector: ${artifact_build_no}"

	sh "echo \"Unpacking sources\" && tar -C \"${target.workspace}\" -xf ${target.source_tarball} && rm -f ${target.source_tarball}"

	// gyroidosimage.tar.zst is extracted once per test pass (the test moves the
	// image) and deleted in the finally below

	// VM-container-tests.sh sources the other scripts from its own directory
	for (name in ['VM-container-tests.sh', 'VM-container-commands.sh', 'VM-management.sh',
	              'settings.sh', 'testdata.sh', 'parse_dedup_cml_errors.py']) {
		writeFile file: "${target.workspace}/${name}", text: libraryResource(name)
	}

	// CML ERROR/FATAL allowlist lives on the yocto mirror so it can change without a merge
	def allowlistPath = "/${env.YOCTO_MIRROR_DIR}/ci/cml_error_allowlist.txt"
	def allowlistMissing = !fileExists(allowlistPath)
	writeFile file: "${target.workspace}/cml_error_allowlist.txt",
		text: allowlistMissing ? "" : readFile(allowlistPath)

	def execNr = env.EXECUTOR_NUMBER?.toInteger() ?: 0
	def sshPort = target.ssh_port ?: (2222 + execNr)
	def vncDisplay = target.vnc_display ?: (1 + execNr)
	def vmName = target.vm_name ?: "testvm-${execNr}"

	// '--test-pkcs11 <module>' in extra_opts: run the suite twice, with softtokens
	// first, then with PKCS#11 tokens. replaceAll, not =~: a Matcher is not
	// CPS-serializable.
	def opts = (target.extra_opts ?: '').trim()
	def softOpts = opts.replaceAll(/--test-pkcs11\s+\S+/, '').trim()
	def passes = (softOpts != opts)
		? [[name: 'soft', opts: softOpts], [name: 'pkcs11', opts: opts]]
		: [[name: null, opts: opts]]

	// Per-pass cap; keep it below the 'Test <buildtype>' stage timeouts in
	// gyroidos/Jenkinsfile (dev: 120 min for two passes, others: 60 min).
	// coreutils timeout instead of the timeout step: an overrun is an ordinary
	// failure, so the next pass still runs and the test's trap still fetches logs.
	def passTimeoutMin = 50

	def runPass = { pass ->
		// names the pass's out dir, CML report job and working dir:
		// '<buildtype>' for a single pass, '<buildtype>-<pass>' otherwise
		def job = pass.name ? "${target.buildtype}-${pass.name}" : target.buildtype
		def label = pass.name ? " (${pass.name})" : ''
		def outDir = "out-${job}"
		// fresh dir per pass: isolates generated configs, kernel update copies
		// and VM state (disk images, OVMF vars, keys) from the other pass
		def passDir = "${target.workspace}/testpass-${job}"

		try {
			// catchError lets the next pass run after a failure; an abort or the
			// stage timeout must propagate, so no further pass starts
			catchError(message: "Integration test${label} failed", stageResult: 'FAILURE', catchInterruptions: false) {
				sh label: "Prepare test dir${label}", script: """
					rm -rf "${passDir}"
					mkdir "${passDir}"
					tar --zstd -S -C "${passDir}" -xf "${target.workspace}/gyroidosimage.tar.zst"
					ln -s ../kernel "${passDir}/kernel"
				"""

				// shebang: [[ ]] needs bash; Jenkins' default is plain sh -xe
				// --dir cds into passDir, so it must precede the relative --image
				sh label: "Perform integration test${label}", script: """#!/bin/bash -e
					if [[ -n "${target.hsm_serial}" ]];then
						schsm_opts="--enable-hsm ${target.hsm_serial} ${target.hsm_vid} ${target.hsm_pid} ${target.hsm_pin}"

						echo "Testing image with \'\$schsm_opts\' and mode \'${target.test_mode}\'"
					else
						schsm_opts=""
						echo "Testing image with mode ${target.test_mode}"
					fi

					rc=0
					CML_DBG=n timeout --kill-after=5m ${passTimeoutMin}m bash ${target.workspace}/VM-container-tests.sh --mode "${target.test_mode}" --dir "${passDir}" --scripts-dir "${target.workspace}/gyroidos/build" --image gyroidosimage.img --pki "${target.workspace}/test_certificates" --name "${vmName}" --ssh ${sshPort} --kill --vnc ${vncDisplay} --log-dir "${target.workspace}/${outDir}/cml_logs" \$schsm_opts ${pass.opts} || rc=\$?
					if [[ \$rc -eq 124 ]]; then
						echo "ERROR: integration test (${job}) exceeded ${passTimeoutMin} min and was terminated"
					fi
					exit \$rc
				"""
			}
		} finally {
			// SKIP_WS_CLEANUP keeps the VM state for post-mortem debugging
			if (!params.SKIP_WS_CLEANUP) {
				sh label: "Remove test dir${label}", script: "rm -rf \"${passDir}\""
			}
		}

		catchError(message: "ASAN output detected${label}", stageResult: 'FAILURE', catchInterruptions: false) {
			sh label: "Check whether ASAN logs generated${label}", script: """#!/bin/bash -e
				if [[ ! -d "${outDir}/cml_logs" ]];then
					# the test failed before fetching logs, so the stage is FAILURE already
					echo "WARNING: ${job}: no CML logs were fetched, ASAN check skipped"
				elif [[ -n "\$(find ${outDir}/cml_logs -name '*asan*')" ]];then
					echo "Found ASAN logs"
					exit 1
				else
					echo "No ASAN logs generated"
				fi
			"""
		}

		// a missing log dir still writes a 'logs_missing' report for stepErrorSummary
		catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE', catchInterruptions: false) {
			sh label: "Check for CML ERROR/FATAL logs${label}", script: """#!/bin/bash -e
				python3 "${target.workspace}/parse_dedup_cml_errors.py" \\
					--log-dir "${outDir}/cml_logs" \\
					--allowlist "${target.workspace}/cml_error_allowlist.txt" \\
					--json-out "${outDir}/cml_errors.json" \\
					--job-name "${job}"
			"""
		}
	}

	try {
		// HSM-based tests need locking, held across all passes
		// Negated to be defensive against bugs when adding new HSM types
		// external_lock: caller already holds the token lock (taken outside its
		// node block) - must not lock again, lockable resources are not reentrant
		if (!target.external_lock && !(target.buildtype in ['asan', 'ccmode', 'dev', 'production', 'pkcs11'])){
			echo "Acquiring lock '${target.buildtype}' for integration test"
			lock(target.buildtype) {
				for (pass in passes) {
					runPass(pass)
				}
			}
		} else {
			for (pass in passes) {
				runPass(pass)
			}
		}
	} finally {
		echo "Archiving CML logs"
		// cml_errors.json feeds the cross-job summary stage (stepErrorSummary)
		archiveArtifacts artifacts: 'out-**/cml_logs/**, out-**/cml_errors.json',
			fingerprint: true, allowEmptyArchive: true
		sh label: "Remove image archive", script: "rm -f \"${target.workspace}/gyroidosimage.tar.zst\""
		if (allowlistMissing) {
			echo "WARNING: CML error allowlist not found at ${allowlistPath} - " +
				"treated as empty, so no benign ERROR/FATAL messages were suppressed."
		}
	}
}

@Field def integrationTestMap = ["genericx86-64": this.&integrationTestX86];

def call(Map target) {
	// params
	// workspace: Jenkins workspace to operate on
	// gyroid_arch: GyroidOS architecture, used to determine manifest
	// gyroid_machine: GyroidOS machine type, used to determine manifest
	// buildtype: Type of image to build
	// selector: Build selector for CopyArtifact step
	// schsm_serial: serial of test schsm
	// schsm_pin: Pin of test schsm
	// external_lock: if true, caller holds the HSM token lock; internal locking is skipped
	// extra_opts: Additional flags for VM-container-tests.sh. If they contain
	//   '--test-pkcs11 <module>', the suite runs twice: first with softtokens
	//   (flag removed, out-<buildtype>-soft/), then with PKCS#11 tokens
	//   (out-<buildtype>-pkcs11/). Otherwise one pass writes out-<buildtype>/.

	echo "Running on host: ${NODE_NAME}"

	echo "Entering stepIntegrationTest with parameters:\n\tworkspace: ${target.workspace}\n\tsource_tarball: ${target.source_tarball}\n\tmanifest_path: ${target.manifest_path}\n\tgyroid_machine: ${target.gyroid_machine}\n\tbuildtype: ${target.buildtype}\n\tselector: ${buildParameter('BUILDSELECTOR')}\n\ttest_mode: ${target.test_mode}\n\thsm_serial: ${target.hsm_serial}\n\thsm_pin: ${target.hsm_pin}\n\textra_opts: ${target.extra_opts}\n\tverbose: ${target.verbose}"

	script {
		def testFunc = integrationTestMap[target.gyroid_machine];
		if (testFunc != null) {
			testFunc(target);
		} else {
			echo "No integration test defined for machine ${target.gyroid_machine}. Skip."
			echo "${target.stage_name}"
			Utils.markStageSkippedForConditional(target.stage_name);
		}
	}
}
