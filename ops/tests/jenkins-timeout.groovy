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
