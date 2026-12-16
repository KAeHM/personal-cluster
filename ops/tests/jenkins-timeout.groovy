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
