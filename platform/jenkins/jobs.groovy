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
        // Keep the webhook smoke check, but do not run a mutable SCM Jenkinsfile
        // on a controller that can provision release agents.
        cps {
            sandbox()
            script("""@Library('kaehm-ci') _
ciAgent('python', 10) {
    checkout changelog: true, poll: true, scm: [
        \$class: 'GitSCM', branches: [[name: '*/main']],
        userRemoteConfigs: [[url: 'https://github.com/KAeHM/jenkins-shared-library.git',
            credentialsId: 'kaehm-library']]
    ]
    sh 'python3 -I -B -m unittest discover -s tests'
}
""")
        }
    }
}

pipelineJob('orblivio-verify') {
    description('Testes básicos da main em pod descartável.')
    logRotator { daysToKeep(30); numToKeep(200) }
    parameters {
        stringParam('REVISION', '', 'SHA completo da main')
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
        stringParam('REVISION', '', 'image2:SHA:TREE ou compile2:SHA:TREE sem envio ao ECR, recebido do job de release')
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


pipelineJob('orblivio-release') {
    properties { disableConcurrentBuilds() }
    description('Entrega manual em Kubernetes com build Windows efêmero no GitHub Actions e recibo Docker. Mudanças de infraestrutura exigem operação manual.')
    logRotator { daysToKeep(90); numToKeep(100) }
    parameters {
        choiceParam('MODE', ['validar', 'compilar', 'preparar', 'publicar'], 'Validar executa os testes básicos. Compilar testa os três builds sem enviar imagem ao ECR. Preparar envia a imagem privada. Publicar libera os três canais.')
        stringParam('REVISION', '', 'SHA completo do commit atual da main')
        textParam('DOCKER_RECEIPT', '', 'Conteúdo do JSON produzido por pnpm ci:docker na árvore escolhida')
    }
    definition {
        cps {
            sandbox()
            script("""@Library('kaehm-ci') _
orblivioRelease(params.REVISION, params.MODE, params.DOCKER_RECEIPT)
""")
        }
    }
}
