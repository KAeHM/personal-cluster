pipelineJob('platform-smoke') {
    description('Verifica um agente efêmero sem publicar artefatos nem alterar aplicações.')
    logRotator { daysToKeep(14); numToKeep(30) }
    parameters {
        choiceParam('PROFILE', ['node-postgres','node','node-pg16','python','kubernetes','playwright','android'], 'Perfil temporário')
    }
    definition {
        cps {
            sandbox()
            script('''
def probes = [
  'node': 'node -v && npm -v',
  'node-postgres': 'node -v',
  'node-pg16': 'node -v',
  'python': 'python3 --version',
  'kubernetes': 'kubectl version --client && kustomize version',
  'playwright': 'node -v && ls /ms-playwright',
  'android': 'java -version && test -x "$ANDROID_HOME/platform-tools/adb" && ls "$ANDROID_HOME/platforms" && ls "$ANDROID_HOME/build-tools"'
]
def profile = params.PROFILE
if (!probes.containsKey(profile)) error('Perfil inválido')
timeout(time: 20, unit: 'MINUTES') {
  node(profile) {
    stage('Agente descartável') {
      container('tools') {
        sh encoding: 'UTF-8', script: 'set -eu; mkdir -p "$HOME"; test "$(id -u)" != 0; test ! -e /var/run/secrets/kubernetes.io/serviceaccount/token; test ! -S /var/run/docker.sock; touch .test; rm .test'
        sh encoding: 'UTF-8', script: probes[profile]
      }
    }
    if (profile in ['node-postgres','node-pg16']) {
      stage('PostgreSQL efêmero') {
        container('postgres') {
          sh encoding: 'UTF-8', script: 'psql -h 127.0.0.1 -U ci -d ci -v ON_ERROR_STOP=1 -c "select current_database(), version()"'
        }
      }
    }
  }
}
''')
        }
    }
}

pipelineJob('library-smoke') {
    description('Carrega a versão fixada da biblioteca e verifica o perfil Python em um pod descartável.')
    logRotator { daysToKeep(14); numToKeep(15) }
    definition {
        cps {
            sandbox()
            script("""@Library('kaehm-ci') _
verifyPlatform('python')
""")
        }
    }
}

pipelineJob('library-source') {
    description('Verifica a branch principal da biblioteca privada em pushes autorizados.')
    logRotator { daysToKeep(14); numToKeep(15) }
    properties {
        pipelineTriggers {
            triggers {
                githubPush()
            }
        }
    }
    definition {
        cpsScm {
            scm {
                git {
                    remote {
                        url('https://github.com/KAeHM/jenkins-shared-library.git')
                        credentials('kaehm-library')
                    }
                    branch('*/main')
                }
            }
            scriptPath('Jenkinsfile')
            lightweight(false)
        }
    }
}

pipelineJob('orblivio-verify') {
    description('Validação interna de main e PRs. Para repetir uma execução, copie REVISION do build correspondente.')
    logRotator { daysToKeep(30); numToKeep(200) }
    parameters {
        stringParam('REVISION', '', 'Identidade completa criada pelo controlador')
    }
    definition {
        cps {
            sandbox()
            script("""@Library('kaehm-ci') _
orblivioVerify(params.REVISION)
""")
        }
    }
}

pipelineJob('orblivio-image') {
    properties { disableConcurrentBuilds() }
    description('Imagem privada de uma main verificada. Não publica releases nem altera os ambientes.')
    logRotator { daysToKeep(30); numToKeep(100) }
    parameters {
        stringParam('REVISION', '', 'Revisão e Check de origem')
    }
    definition {
        cps {
            sandbox()
            script("""@Library('kaehm-ci') _
orblivioImage(params.REVISION)
""")
        }
    }
}
