pipelineJob('platform-smoke') {
    description('Verifica a infraestrutura sem obter credenciais nem publicar artefatos.')
    disabled(false)
    logRotator { daysToKeep(14); numToKeep(20) }
    definition {
        cps {
            script('''echo 'Jenkins pronto' ''')
            sandbox()
        }
    }
}
