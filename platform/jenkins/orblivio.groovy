// Controller-only reconciliation. The job never receives the Checks credential.
// A cold start recovers from GitHub Checks and the persisted job parameters.
import com.cloudbees.plugins.credentials.SystemCredentialsProvider
import groovy.json.JsonOutput
import groovy.json.JsonSlurperClassic
import hudson.model.*
import hudson.security.ACL
import java.net.http.*
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import jenkins.model.InterruptedBuildAction
import jenkins.model.Jenkins
import org.jenkinsci.plugins.workflow.libs.GlobalUntrustedLibraries
import org.jenkinsci.plugins.workflow.libs.LibrariesAction
import jenkins.util.Timer

class OrblivioChecks {
    static final String REPO = 'KAeHM/comunidades'
    static final String CHECK = 'Jenkins / Orblivio verify'
    static final String JOB = 'orblivio-verify'
    static final String LINK = "https://jenkins.kaehm.dev/job/${JOB}/"
    static final String START = '2026-12-15T19:34:00Z'
    static final Logger log = Logger.getLogger('ci.orblivio')
    final http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    final Map candidates = [:]
    def credential

    def api(String path, String method = 'GET', Map data = null) {
        def req = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/${REPO}/${path}"))
            .header('Accept','application/vnd.github+json').header('User-Agent','KAeHM-CI')
            .header('Authorization', 'Bearer ' + credential.password.plainText)
            .timeout(Duration.ofSeconds(20))
        if (data != null) req.header('Content-Type','application/json').method(method,
            HttpRequest.BodyPublishers.ofString(JsonOutput.toJson(data)))
        def response = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() >= 300) throw new IOException("GitHub ${method} ${path} HTTP ${response.statusCode()}")
        new JsonSlurperClassic().parseText(response.body())
    }

    static boolean eligible(p) {
        p.base.ref == 'main' && p.base.repo.full_name == REPO && p.head.repo?.full_name == REPO &&
            p.head.repo.private && p.user.login == 'KAeHM' && p.updated_at >= START
    }

    static boolean panel(path) {
        path ==~ /(?:apps\/admin\/.*|server\/admin\/.*|tests\/panel\/.*|tsconfig\.admin\.json|ops\/orblivio\/admin-role\.sql|docs\/37-admin-console\.md)/
    }

    String revision(p, String main) {
        def n = p.number
        def head = p.head.sha
        def key = "${n}:${main}:${head}".toString()
        if (candidates.containsKey(key)) return candidates[key]
        def pr = api("pulls/${n}")
        if (!eligible(pr) || pr.state != 'open' || !pr.mergeable || !pr.merge_commit_sha ||
            pr.base.sha != main || pr.head.sha != head) return null
        if (pr.changed_files <= 100) {
            def files = api("pulls/${n}/files?per_page=100")
            if (files && files.size() == pr.changed_files &&
                files.every { panel(it.filename) && (!it.previous_filename || panel(it.previous_filename)) }) {
                candidates[key] = null
                return null
            }
        }
        def merge = api("git/commits/${pr.merge_commit_sha}")
        if (merge.parents*.sha != [main,head]) return null
        candidates[key] = "orb1:${key}:${merge.sha}:${merge.tree.sha}".toString()
    }

    static String identity(run) {
        run?.getAction(ParametersAction)?.getParameter('REVISION')?.value
    }

    def latest(String id) {
        def sha = id.split(':')[3]
        def result = api("commits/${sha}/check-runs?app_id=${credential.appID}&filter=all&per_page=100")
        result.check_runs.findAll { it.name == CHECK && it.external_id == id &&
            it.app.id.toString() == credential.appID && it.head_sha == sha }.max { it.id }
    }

    // A controller upgrade can resume a build with the former deadline. Only
    // a Jenkins timeout on an older immutable pin can be retried automatically.
    static boolean expiredOnPreviousPin(run, String pin) {
        if (!run || run.isBuilding() || run.result != Result.ABORTED || !(pin ==~ /[a-f0-9]{40}/)) return false
        if (run.startTimeInMillis < System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)) return false
        def causes = run.getAction(InterruptedBuildAction)?.causes
        if (causes?.size() != 1 || causes.first().class.name !=
            'org.jenkinsci.plugins.workflow.steps.TimeoutStepExecution$ExceededTimeout') return false
        def previous = run.getAction(LibrariesAction)?.libraries?.find { it.name == 'kaehm-ci' }?.version
        previous ==~ /[a-f0-9]{40}/ && previous != pin
    }

    // The operator can only name the latest unsuccessful check for a current
    // candidate. A new check gets another ID and consumes the request.
    static boolean operatorRetry(check, run, String request) {
        if (!(request ==~ /[1-9][0-9]{0,18}/) || !run || run.isBuilding()) return false
        check?.status == 'completed' && check.id?.toString() == request &&
            check.details_url == LINK + run.number + '/' &&
            ((run.result == Result.FAILURE && check.conclusion == 'failure') ||
             (run.result == Result.ABORTED && check.conclusion == 'cancelled'))
    }

    // Count Workflow jobs, not the individual Kubernetes queue entries they create.
    // Read the queue before runs so a starting build cannot fall between snapshots.
    static Set occupied(j, verify) {
        def jobs = [verify] + ['orblivio-image','library-source','library-smoke','platform-smoke'].collect { j.getItem(it) }.findAll { it }
        Set active = new HashSet()
        for (def item : j.queue.items) {
            if (jobs.contains(item.task)) active.add(item.task == verify ? identity(item) : item.task.name)
        }
        for (def job : jobs) {
            for (def run : job.builds.limit(200)) {
                if (run.isBuilding()) active.add(job == verify ? identity(run) : job.name)
            }
        }
        return active
    }

    void reconcile(job, String id, String pin, String request, Set active) {
        def check = latest(id)
        def run = job.builds.limit(200).find { identity(it) == id }
        def url = run ? LINK + run.number + '/' : null
        boolean retry = operatorRetry(check, run, request) || (check?.status == 'completed' && check.conclusion == 'cancelled' &&
            check.details_url == url && expiredOnPreviousPin(run, pin))
        if (!retry && check?.status == 'completed' && (!run || check.details_url == url ||
            (check.details_url?.startsWith(LINK) && check.details_url.tokenize('/').last().toInteger() > run.number))) return
        def head = id.split(':')[3]
        if (!run || retry) {
            if (active.size() >= 2 || active.contains(id)) return
            def params = new ParametersAction(new StringParameterValue('REVISION', id))
            if (job.scheduleBuild2(0, new CauseAction(new Cause.RemoteCause('127.0.0.1','GitHub revision')), params)) {
                active.add(id)
                log.info("Enqueued ${id}")
                if (!check || retry) api('check-runs','POST',[name:CHECK,head_sha:head,external_id:id,status:'queued',details_url:LINK])
            }
            return
        }
        // A queued retry must not inherit the previous run's failure.
        if (active.contains(id) && !run.isBuilding() && check?.status == 'queued') return
        def update = [details_url:url, status:'in_progress']
        if (!run.isBuilding() && run.result != null) {
            update.status = 'completed'
            update.conclusion = run.result == Result.SUCCESS ? 'success' :
                (run.result == Result.ABORTED ? 'cancelled' : 'failure')
            update.output = [title:"Jenkins #${run.number} · ${run.result}", summary:"Revisão verificada pelo job privado `${JOB}`.\n\n`${id}`"]
        }
        if (!check || (check.details_url != LINK && check.details_url != url)) {
            api('check-runs','POST',[name:CHECK,head_sha:head,external_id:id] + update)
        } else if (check.status != update.status || check.details_url != url) {
            api("check-runs/${check.id}",'PATCH',update)
        }
    }

    static final String IMAGE = 'Jenkins / Orblivio image'
    static final String IMAGE_LINK = 'https://jenkins.kaehm.dev/job/orblivio-image/'

    static boolean requestedImage(String request, check) {
        request ==~ /[1-9][0-9]{0,18}/ && check?.status == 'completed' &&
            check.conclusion == 'success' && check.id.toString() == request &&
            check.details_url ==~ /https:\/\/jenkins\.kaehm\.dev\/job\/orblivio-verify\/[1-9][0-9]*\//
    }

    // A successful candidate is only a digest. Deployment requires a separate Nexo approval.
    void images(j, Set active, String mainId) {
        def imageJob = j.getItem('orblivio-image')
        if (!imageJob) return
        def file = new File('/var/run/secrets/kubernetes.io/serviceaccount/image-orblivio')
        String request = file.isFile() ? file.text.trim() : ''
        if (request) log.info('Orblivio image request received')
        def parts = request.split('-', -1)
        String retry = parts.length == 2 ? parts[1] : ''
        if (parts.length > 1) request = (parts.length == 2 && retry ==~ /[1-9][0-9]{0,18}/) ? parts[0] : ''
        def previous = imageJob.lastBuild
        String revision = identity(previous)
        def fields = mainId.split(':')
        def main = fields[3]
        def tree = fields[5]
        boolean busy = imageJob.isBuilding() || imageJob.inQueue
        if (revision && revision ==~ /image1:[0-9a-f]{40}:[0-9a-f]{40}:[1-9][0-9]{0,18}/) {
            def sha = revision.split(':')[1]
            def data = api("commits/${sha}/check-runs?app_id=${credential.appID}&filter=all&per_page=100")
            def saved = data.check_runs.findAll { it.name == IMAGE && it.external_id == revision &&
                it.head_sha == sha && it.app.id.toString() == credential.appID }.max { it.id }
            String link = IMAGE_LINK + previous.number + '/'
            if (!saved || saved.status != 'completed' || saved.details_url != link) {
                def update = [details_url:link, status:'in_progress']
                if (!previous.isBuilding() && previous.result != null) {
                    String digest = previous.description ?: ''
                    boolean success = previous.result == Result.SUCCESS && digest ==~ /sha256:[a-f0-9]{64}/
                    update.status = 'completed'
                    update.conclusion = success ? 'success' : (previous.result == Result.ABORTED ? 'cancelled' : 'failure')
                    update.output = [title:"Orblivio · image #${previous.number}",
                        summary:success ? "image1:${previous.number}:${digest}" : 'Nenhum digest aprovado. Consulte o job privado.']
                }
                if (!saved || saved.details_url != link)
                    api('check-runs','POST',[name:IMAGE,head_sha:sha,external_id:revision] + update)
                else if (update.status != saved.status)
                    api("check-runs/${saved.id}",'PATCH',update)
                return
            }
            if (revision == "image1:${main}:${tree}:${request}") {
                if (!retry || saved.id.toString() != retry || !(saved.conclusion in ['failure','cancelled'])) return
            } else if (retry) return
        } else if (retry) return
        if (!request) return
        if (busy || active.size() >= 2) {
            log.info('Orblivio image waiting for a free executor')
            return
        }
        def check = latest(mainId)
        if (!requestedImage(request, check)) {
            log.warning("Orblivio image rejected. Current CI ${check?.id}, state ${check?.status}/${check?.conclusion}, matches request ${check?.id?.toString() == request}, link ${check?.details_url ==~ /https:\/\/jenkins\.kaehm\.dev\/job\/orblivio-verify\/[1-9][0-9]*\//}")
            return
        }
        String id = "image1:${main}:${tree}:${request}"
        def params = new ParametersAction(new StringParameterValue('REVISION', id))
        def scheduled = imageJob.scheduleBuild2(0,new CauseAction(new Cause.RemoteCause('127.0.0.1','Verified main image')),params)
        log.info("Orblivio image ${id} scheduled: ${scheduled != null}")
    }

    long heartbeat = 0
    void tick() {
        if (System.currentTimeMillis() - heartbeat > 300000L) {
            heartbeat = System.currentTimeMillis()
            log.info('Orblivio CI reconciliation active')
        }
        def j = Jenkins.get()
        def job = j.getItem(JOB)
        if (!job || j.isQuietingDown()) return
        credential = SystemCredentialsProvider.getInstance().credentials.find { it.id == 'orblivio-checks' }
        if (!credential) throw new IllegalStateException('Missing CI credential')
        def tip = api('commits/main')
        def main = tip.sha
        def ids = ["orb1:0:${main}:${main}:${main}:${tip.commit.tree.sha}".toString()]
        if (candidates.size() > 300) candidates.clear()
        for (int page = 1; ; page++) {
            def rows = api("pulls?base=main&state=open&sort=updated&direction=desc&per_page=100&page=${page}")
            for (def p : rows.findAll { eligible(it) }) {
                def id = revision(p, main)
                if (id) ids.add(id)
            }
            if (rows.size() < 100 || rows.last().updated_at < START) break
        }
        for (def item : j.queue.items) {
            if (item.task != job) continue
            String id = identity(item)
            if (id ==~ /orb1:[0-9]+(:[a-f0-9]{40}){4}/ && !ids.contains(id) && j.queue.cancel(item)) {
                def old = latest(id)
                if (old?.status == 'queued') api("check-runs/${old.id}",'PATCH',[status:'completed',conclusion:'cancelled'])
            }
        }
        for (def run : job.builds.limit(200)) {
            def id = identity(run)
            if (!id || ids.contains(id) || !(id ==~ /orb1:[0-9]+(:[a-f0-9]{40}){4}/)) continue
            if (run.isBuilding()) run.doStop()
            if (run.startTimeInMillis > System.currentTimeMillis() - 3600000) {
                def old = latest(id)
                if (old && old.status != 'completed') api("check-runs/${old.id}",'PATCH',[status:'completed',conclusion:'cancelled'])
            }
        }
        String pin = GlobalUntrustedLibraries.get().libraries.find { it.name == 'kaehm-ci' }?.defaultVersion
        Set active = occupied(j, job)
        // Give the library probe priority when recovering from a controller upgrade.
        def source = j.getItem('library-source')
        if (expiredOnPreviousPin(source?.lastBuild, pin) && active.isEmpty()) {
            if (source.inQueue || source.scheduleBuild2(0, new CauseAction(new Cause.RemoteCause('127.0.0.1','CI library upgrade')))) return
        }
        def file = new File('/var/run/secrets/kubernetes.io/serviceaccount/retry-orblivio')
        String request = file.isFile() ? file.text.trim() : ''
        // Always update running Checks, even with no free slot. Prefer main, then older PRs.
        reconcile(job, ids.first(), pin, request, active)
        ids.drop(1).reverse().each { reconcile(job, it, pin, request, active) }
        images(j, active, ids.first())
    }
}

def monitor = new OrblivioChecks()
Timer.get().scheduleWithFixedDelay({
    def context = ACL.as2(ACL.SYSTEM2)
    try {
        monitor.tick()
    } catch (LinkageError e) {
        OrblivioChecks.log.severe("CI reconciliation linkage: ${e.class.simpleName}")
    } catch (Exception e) {
        OrblivioChecks.log.warning("CI reconciliation: ${e.class.simpleName}: ${e.message?.take(160)}")
    } finally {
        context.close()
    }
} as Runnable, 25, 55, TimeUnit.SECONDS)
