// vars/ntfy.groovy
import groovy.json.JsonOutput
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

/**
 * Publishes a message to an ntfy topic (JSON publish).
 *
 *   ntfy.send('fluentbit-deploy #12 failed', 'stage Deploy', 4, ['x'])
 *
 * The access token comes from a Jenkins "Secret text" credential and reaches
 * curl only through the environment: no Groovy interpolation into the shell
 * script, so it is never part of the command line or the build log.
 * Title and message are passed the same way, so quotes in them are harmless.
 *
 * A failed publish is logged and swallowed: a notification must never fail
 * the build it reports on. Needs a node context and curl on the agent.
 *
 * @param title    notification title
 * @param message  notification body
 * @param priority 1 (min) .. 5 (max), default 3
 * @param tags     ntfy tags / emoji short codes, e.g. ['x'], ['white_check_mark']
 * @param opts     optional: topic (default 'cicd'), url (default https://ntfy.srvx.cc),
 *                 credentialsId (default 'ntfy-cicd-token'), click (default env.BUILD_URL)
 */
def send(String title, String message, int priority = 3, List tags = [], Map opts = [:]) {
    def payload = [
        topic   : opts.topic ?: 'cicd',
        title   : title ?: '',
        message : message ?: '',
        priority: Math.max(1, Math.min(5, priority)),
        tags    : tags ?: [],
    ]
    def click = opts.containsKey('click') ? opts.click : env.BUILD_URL
    if (click) {
        payload.click = click
    }
    try {
        withEnv([
            "NTFY_URL=${opts.url ?: 'https://ntfy.srvx.cc'}",
            "NTFY_BODY=${JsonOutput.toJson(payload)}",
        ]) {
            withCredentials([string(credentialsId: opts.credentialsId ?: 'ntfy-cicd-token', variable: 'NTFY_TOKEN')]) {
                def code = sh(returnStdout: true, script: '''
                    set +x
                    curl -sS -o /dev/null -w '%{http_code}' --max-time 15 \
                      -H "Authorization: Bearer $NTFY_TOKEN" \
                      -H 'Content-Type: application/json' \
                      -H 'User-Agent: jenkins-ntfy/1.0' \
                      --data-binary "$NTFY_BODY" "$NTFY_URL" || true
                ''').trim()
                if (code != '200') {
                    echo "ntfy: publish failed, HTTP ${code ?: 'none'}"
                }
            }
        }
    } catch (FlowInterruptedException e) {
        throw e
    } catch (Exception e) {
        echo "ntfy: publish failed: ${e.message}"
    }
}
