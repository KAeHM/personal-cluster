// Offline Jenkins fixture only. Concatenate this file after the class section
// of platform/jenkins/orblivio.groovy, before the controller timer is created.
// In a disposable Jenkins with the pinned plugins and no network, use:
//   sed '/^def monitor =/,$d' platform/jenkins/orblivio.groovy > /tmp/recovery.groovy
//   cat ops/tests/jenkins-timeout.groovy >> /tmp/recovery.groovy
// Mount the result under init.groovy.d for the test and check for the pass line.
// No GitHub client or production scheduler is started by this fixture.
def action = [:]
def aborted = [result:Result.ABORTED,isBuilding:{false},startTimeInMillis:System.currentTimeMillis(),getAction:{ type -> action[type] }]
def pin = 'a'*40
def other = 'b'*40
def tClass = Jenkins.get().pluginManager.uberClassLoader.loadClass('org.jenkinsci.plugins.workflow.steps.TimeoutStepExecution$ExceededTimeout')
def exceeded = tClass.getConstructor(String).newInstance('1')
action[InterruptedBuildAction] = [causes:[exceeded]]
action[LibrariesAction] = [libraries:[[name:'kaehm-ci',version:other]]]
assert OrblivioChecks.expiredOnPreviousPin(aborted,pin)
assert !OrblivioChecks.expiredOnPreviousPin(aborted,other)
assert !OrblivioChecks.expiredOnPreviousPin(aborted+ [isBuilding:{true}],pin)
assert !OrblivioChecks.expiredOnPreviousPin(aborted+ [startTimeInMillis:0],pin)
assert !OrblivioChecks.expiredOnPreviousPin(aborted+ [result:Result.FAILURE],pin)
assert !OrblivioChecks.expiredOnPreviousPin(aborted+ [result:Result.SUCCESS],pin)
assert !OrblivioChecks.expiredOnPreviousPin(aborted,'main')
action[InterruptedBuildAction] = [causes:[new Object()]]
assert !OrblivioChecks.expiredOnPreviousPin(aborted,pin)
assert !OrblivioChecks.expiredOnPreviousPin(null,pin)
OrblivioChecks.log.info('KAeHM passed nine timeout checks')

def finished = [number:7,result:Result.FAILURE,isBuilding:{false}]
def check = [id:123456789012L, status:'completed', conclusion:'failure', details_url:OrblivioChecks.LINK+'7/']
def request = check.id.toString()
assert OrblivioChecks.operatorRetry(check,finished,request)
assert OrblivioChecks.operatorRetry(check+[conclusion:'cancelled'],finished+[result:Result.ABORTED],request)
for (def bad in ['', '7', '123456789013', '1/2', 'jenkins:123456789012', ' 123456789012', null]) {
    assert !OrblivioChecks.operatorRetry(check,finished,bad)
}
for (def changed in [[status:'queued'],[details_url:OrblivioChecks.LINK+'6/'],[conclusion:'success'],[id:123456789013L]]) {
    assert !OrblivioChecks.operatorRetry(check+changed,finished,request)
}
assert !OrblivioChecks.operatorRetry(null,finished,request)
assert !OrblivioChecks.operatorRetry(check,null,request)
assert !OrblivioChecks.operatorRetry(check,finished+[isBuilding:{true}],request)
assert !OrblivioChecks.operatorRetry(check,finished+[result:Result.SUCCESS],request)
OrblivioChecks.log.info('KAeHM passed manual retry checks')

def verified = [id:12345,status:'completed',conclusion:'success',details_url:OrblivioChecks.LINK+'8/']
assert OrblivioChecks.requestedImage('12345',verified)
for (def patch in [[id:12346],[status:'in_progress'],[conclusion:'failure'],[details_url:'https://example.org/']]) {
    assert !OrblivioChecks.requestedImage('12345',verified+patch)
}
assert !OrblivioChecks.requestedImage('',verified)
assert !OrblivioChecks.requestedImage('12345',null)
OrblivioChecks.log.info('KAeHM passed image trigger checks')

// No external calls or actual jobs. Simulate three candidates in one poll and
// another poll while one run is still waiting to start.
class QueueProbe extends OrblivioChecks {
    List events = []
    def latest(String id) { null }
    def api(String path, String method='GET', Map data=null) {
        assert path == 'check-runs' && method == 'POST'
        events << data
    }
}
def revisions = (0..2).collect { "orb1:${it}".toString() + (':' + pin) * 4 }
def queued = []
def history = []
def verifier = [name:OrblivioChecks.JOB, builds:[limit:{ int count -> history }]]
verifier.scheduleBuild2 = { delay, cause, params ->
    queued << [task:verifier, getAction:{ type -> type == ParametersAction ? params : null }]
    true
}
def instance = [queue:[items:queued], getItem:{ String name -> null }]
def probe = new QueueProbe()
def cycle = {
    def active = OrblivioChecks.occupied(instance,verifier)
    revisions.each { probe.reconcile(verifier,it,pin,'',active) }
}
cycle()
assert queued.collect { OrblivioChecks.identity(it) } == revisions[0..1]
cycle()
assert queued.size() == 2
def running = queued.remove(0) + [number:1, isBuilding:{ true }]
history << running
cycle()
assert queued.size() == 1 && probe.events.last().status == 'in_progress'
running.isBuilding = { false }
running.result = Result.SUCCESS
cycle()
assert queued.collect { OrblivioChecks.identity(it) } == revisions[1..2]
assert probe.events.find { it.status == 'completed' && it.conclusion == 'success' }
assert probe.events.findAll { it.status == 'queued' }*.external_id == revisions
OrblivioChecks.log.info('KAeHM passed parallel scheduling checks')
