// vars/trivyImage.groovy

/**
 * Scans a built image for vulnerabilities BEFORE it is pushed.
 *
 * Fits the kaniko + crane build pod: kaniko writes the image to a tar
 * (`--no-push --tar-path=/out/image.tar`), this step scans the tar in its own
 * container, and only then creates the file the push container waits for.
 * A failed gate leaves that file absent, so nothing reaches the registry.
 *
 *   // pod yaml: add trivyImage.containerYaml() next to the kaniko container
 *   container('kaniko') { sh '/kaniko/executor ... --no-push --tar-path=/out/image.tar' }
 *   trivyImage(tar: '/out/image.tar', readyFile: '/out/ready')   // gate
 *   trivyImage(tar: '/out/image.tar', readyFile: '/out/ready', gate: false)  // report only
 *
 * Defaults follow the platform policy: CRITICAL only, unfixed ones ignored
 * (nothing to do about them in a build), exit 1 fails the stage. With
 * gate: false the findings go to the log and the report file, the build goes on
 * and is marked UNSTABLE -- for a week of observation before the gate is on.
 *
 * The vulnerability database is downloaded on every run (the pod is fresh);
 * about 1 minute. Runs in the pod's 'trivy' container, which has no registry
 * credentials and never sees the push secret.
 *
 * @param args.tar        image tar written by kaniko (required)
 * @param args.readyFile  file to create when the image may be pushed (optional)
 * @param args.gate       true (default): fail on findings; false: report only
 * @param args.severity   default 'CRITICAL'
 * @param args.ignoreUnfixed default true
 * @param args.container  default 'trivy'
 * @param args.report     JSON report path, archived if set (default: none)
 * @return number of findings (0 when clean)
 */
def call(Map args) {
    if (!args?.tar) { error('trivyImage: tar is required') }
    boolean gate = args.containsKey('gate') ? args.gate as boolean : true
    boolean ignoreUnfixed = args.containsKey('ignoreUnfixed') ? args.ignoreUnfixed as boolean : true
    int rc = 0
    container(args.container ?: 'trivy') {
        withEnv([
            "SCAN_TAR=${args.tar}",
            "TRIVY_SEVERITY=${args.severity ?: 'CRITICAL'}",
            "TRIVY_IGNORE_UNFIXED=${ignoreUnfixed}",
            "SCAN_REPORT=${args.report ?: ''}",
        ]) {
            rc = sh(returnStatus: true, label: 'trivy image', script: '''
                set -u
                # sh runs with -e: without `|| rc=$?` a finding (exit 1) ends the
                # script here and the JSON report is never written.
                rc=0
                trivy image --input "$SCAN_TAR" --scanners vuln --exit-code 1 \\
                    --no-progress --skip-version-check --format table || rc=$?
                if [ -n "$SCAN_REPORT" ]; then
                    trivy image --input "$SCAN_TAR" --scanners vuln --skip-db-update \\
                        --no-progress --skip-version-check --format json --output "$SCAN_REPORT" || true
                fi
                exit $rc
            ''')
        }
    }
    // trivy: 1 = findings (our --exit-code), anything else = the scan itself broke.
    if (rc != 0 && rc != 1) {
        error("trivyImage: scan failed (exit ${rc}), the image is not pushed")
    }
    if (args.report) {
        archiveArtifacts artifacts: args.report.replaceFirst('^/', ''), allowEmptyArchive: true
    }
    if (rc == 1) {
        if (gate) {
            error("trivyImage: ${args.severity ?: 'CRITICAL'} vulnerabilities with a fix in the image, not pushed (see the table above)")
        }
        unstable("trivyImage: ${args.severity ?: 'CRITICAL'} vulnerabilities found (report only, gate is off)")
    }
    if (args.readyFile) {
        container(args.container ?: 'trivy') {
            withEnv(["SCAN_READY=${args.readyFile}"]) {
                sh label: 'release image for push', script: 'touch "$SCAN_READY"'
            }
        }
    }
    return rc
}

/**
 * Pod yaml for the trivy container, to paste into a build pod's `containers:`.
 * Mount the volume that holds the kaniko tar at the same path.
 *
 * @param volume     volume name (default 'out')
 * @param mountPath  default '/out'
 * @param indent     spaces before '- name:' (default 4)
 */
String containerYaml(Map opts = [:]) {
    String pad = ' ' * (opts.indent ?: 4)
    return """\
${pad}- name: trivy
${pad}  image: ${IMAGE}
${pad}  command: ["sh", "-c", "sleep 3600"]
${pad}  env:
${pad}    - { name: TRIVY_CACHE_DIR, value: /tmp/trivy }
${pad}    - { name: TRIVY_SEVERITY, value: CRITICAL }
${pad}  resources:
${pad}    requests: { cpu: "200m", memory: "512Mi", ephemeral-storage: "1Gi" }
${pad}    limits:   { cpu: "1", memory: "2Gi", ephemeral-storage: "3Gi" }
${pad}  volumeMounts:
${pad}    - { name: ${opts.volume ?: 'out'}, mountPath: ${opts.mountPath ?: '/out'} }
"""
}

// Pinned by digest: a scanner is a supply-chain target like any other tool.
// aquasec/trivy 0.77.0 (2026-12-01).
@groovy.transform.Field
final String IMAGE = 'aquasec/trivy:0.77.0@sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36'
