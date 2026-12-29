# Jenkins na Contabo

O controlador executa uma réplica em `cp-1`, com volume local de 10 GiB e zero executores. O Argo CD reconcilia a Application `jenkins` a partir de [platform/jenkins](../platform/jenkins). O arquivo `controller.yaml` descreve o Deployment e o armazenamento. O `controller.yml` configura o Jenkins via JCasC. Os jobs são declarados em `jobs.groovy`.

## Acesso

Conecte o dispositivo administrativo à VPN privada de QA. [Jenkins](https://jenkins.kaehm.dev/) deve resolver para `10.203.8.10` pelo DNS `10.203.8.53`. A entrada `qaprivate` permite somente a origem do dispositivo administrativo. O certificado vale também nas duas bordas públicas, que devolvem 404 para a interface. O painel [Jenkins · CI pessoal](https://grafana.kaehm.dev/d/jenkins-contabo) mostra a fila, o estado do controlador, os agentes e o último backup agendado.

O login usa o GitHub App privado via OAuth. A matriz de permissões concede administração apenas a `KAeHM`. O callback `/securityRealm/finishLogin` exige o mesmo acesso privado. Somente `POST /github-webhook/` é exposto na borda pública, em um listener separado. O plugin do Jenkins valida o HMAC SHA-256. Os resultados ficam no Jenkins. O App não tem permissão para publicar checks e o plugin de publicação fica fora do lock.

Os valores do App são montados a partir de `ci-system/jenkins-github`. Para rotacionar, use uma chave privada PKCS#8 e o certificado público do Sealed Secrets. Substitua os valores selados e reinicie o controlador quando não houver execuções. Valide o login e o checkout antes de revogar uma chave antiga. Em caso de perda de acesso, restaure temporariamente a configuração inicial de `fada793` via GitOps, mantendo o PVC, o DNS privado e o acesso restrito. Ela usa o login local de emergência no Secret `jenkins-local`. Retorne à autenticação GitHub após corrigir o App.

Ao reconstruir o gateway do cp-1, inclua as duas linhas abaixo em `/etc/wireguard/qa-dns.conf`, preservando as entradas existentes. Valide com `dnsmasq --test --conf-file=/etc/wireguard/qa-dns.conf` antes de reiniciar `qa-vpn-dns.service`. Confira a resolução de QA e Jenkins.

```ini
host-record=jenkins.kaehm.dev,10.203.8.10
local=/jenkins.kaehm.dev/
```

## Verificar a plataforma

Para validar os manifests sem acessar o cluster, execute `python3 ops/check-jenkins.py` com PyYAML e kubectl. O teste também interpreta o YAML dos agentes dentro da configuração do Jenkins.

1. Execute [platform-smoke](https://jenkins.kaehm.dev/job/platform-smoke/) com um dos perfis. Confira `Finished: SUCCESS` e a remoção do pod.
2. Execute [library-smoke](https://jenkins.kaehm.dev/job/library-smoke/) para carregar a revisão fixada da biblioteca e rodar Python em um agente novo.
3. Ao adicionar um job via Job DSL, confira se ele aparece no painel. Se estiver ausente após a primeira inicialização, use `Gerenciar Jenkins` → `Configuration as Code` → `Reload configuration` e verifique novamente.
4. Em caso de fila, confira primeiro o estado do pod e a quota. Para uma imagem ainda ausente no worker, aguarde o download. O perfil Android é o maior.

```sh
kubectl --context personal-contabo -n argocd get application jenkins
kubectl --context personal-contabo -n ci-system get deploy,pvc,cronjob,certificate,sealedsecret
kubectl --context personal-contabo -n ci-build get pods,resourcequota
kubectl --context personal-contabo -n ci-build get events --sort-by=.metadata.creationTimestamp
```

| Perfil | Ferramentas ou validação |
| --- | --- |
| `node` | Node 24, npm e Corepack para pnpm |
| `node-pg16` | Node 24 com PostgreSQL 16 local ao pod |
| `node-postgres` | Node 24 com PostgreSQL 17 local ao pod |
| `python` | Python 3.13 |
| `kubernetes` | kubectl e Kustomize para validação local |
| `playwright` | Node e navegadores da imagem Playwright 1.56.1 |
| `android` | Java e SDK da imagem Android 2026.11 |

O banco escuta em `127.0.0.1` e o agente recebe `DATABASE_URL`. Cada execução tem um pod com o workspace efêmero. O Jenkins pode manter dois pods simultâneos em `worker-1` na Europa. A quota conjunta é de 5 CPUs, 8 GiB de RAM e 30 GiB temporários. Os perfis Node do Orblivio reservam 1,5 CPU e 3 GiB por pod. As ferramentas podem usar 2,25 CPUs e o agente de conexão até 0,25 CPU. O controlador e o backup ficam em `cp-1`. A renovação do ECR e o cache ficam em `worker-1`. A classe `jenkins-disposable` tem prioridade negativa e não pode preemptar outras cargas. Os agentes rodam sem root, credenciais da API ou socket Docker. A publicação de imagem está restrita ao perfil dedicado.

Autorize apenas código interno revisado. Um Jenkinsfile controla etapas e pode solicitar um pod pelo plugin Kubernetes. Trate quem pode alterar a pipeline como operador de CI. Antes de receber contribuições externas, isole a execução em outro ambiente. Não injete chaves de produção nos agentes.

## Biblioteca privada

A biblioteca [kaehm-ci](https://github.com/KAeHM/jenkins-shared-library) roda em sandbox. A versão é um SHA completo, sem substituição por Jenkinsfile. O GitHub App tem leitura de código, metadados e PRs somente na biblioteca selecionada. Não conceda acesso de escrita ou acesso a todos os repositórios.

O job [library-source](https://jenkins.kaehm.dev/job/library-source/) usa um pipeline fixo para obter a branch `main` e executar os testes Python em um pod descartável. Execute-o uma vez após um bootstrap para registrar o SCM no Jenkins. O gatilho `githubPush` consulta a revisão ao receber o webhook e dispara o job se a branch mudou. A definição em `jobs.groovy` usa a versão fixada da biblioteca. Um push por si só não promove uma versão nova.

Para atualizar, revise a alteração da biblioteca e use o SHA completo em `globalUntrustedLibraries` em `controller.yml`. Execute `python3 ops/check-jenkins.py` na raiz da plataforma e entregue a alteração via GitOps. Após a reconciliação, confira `library-smoke` e o SHA exibido no console. A integração das aplicações exige autorização separada para cada repositório.

## Backup e recuperação

O CronJob `jenkins-backup` roda às 04h17 de São Paulo. Guarda o contador, os registros de execuções concluídas e os grafos das etapas. Os arquivos podem conter metadados dos builds. Trate-os como privados. Logs, artefatos, workspaces, execuções em andamento, contas e chaves do controlador ficam fora da cópia. Configuração, plugins, jobs e segredos selados são recuperados pelo GitOps. Guarde separadamente a chave de recuperação do Sealed Secrets conforme o plano da plataforma.

A stack `personal-contabo-jenkins-backup` usa [CloudFormation](../aws/jenkins/backup.yaml) em `eu-central-1`. O bucket é privado, com criptografia, versões, expiração de 14 dias e mais dois dias para versões antigas. A identidade do job só pode gravar em `history/`. Use uma sessão administrativa separada para restaurar. O indicador no Grafana acompanha o CronJob a partir do primeiro ciclo agendado.

```sh
nome="jenkins-backup-teste-$(date +%s)"
kubectl --context personal-contabo -n ci-system create job --from=cronjob/jenkins-backup "$nome"
kubectl --context personal-contabo -n ci-system wait --for=condition=complete job/"$nome" --timeout=15m
bucket=$(aws cloudformation describe-stacks --region eu-central-1 --stack-name personal-contabo-jenkins-backup --query 'Stacks[0].Outputs[?OutputKey==`Bucket`].OutputValue' --output text)
aws s3api list-objects-v2 --region eu-central-1 --bucket "$bucket" --prefix history/ --query 'Contents[].[Key,Size]'
aws s3api get-object --region eu-central-1 --bucket "$bucket" --key "$OBJETO" --checksum-mode ENABLED history.tgz
tar -tzf history.tgz
```

1. Se o nó do volume falhar, verifique a possibilidade de recuperar o armazenamento antes de substituir o PVC. A indisponibilidade do Jenkins interrompe o CI. As aplicações implantadas continuam em execução.
2. Recrie a configuração e os secrets a partir do GitOps. Se o cluster for novo, restaure antes as chaves do Sealed Secrets ou gere novos segredos e sele-os para o destino.
3. Em um diretório vazio e isolado, com o Jenkins parado, extraia apenas arquivos regulares relativos sob `jobs/`. Rejeite links, caminhos absolutos e travessia de diretórios. Preserve os XML dos grafos junto aos respectivos `build.xml` e o contador. Garanta acesso ao UID e GID 1000.
4. Inicie a mesma versão do Jenkins e os plugins do lock, com as definições declarativas dos jobs. Compare números e resultados na API, verifique se o próximo número é maior que os restaurados e execute o smoke em um ambiente controlado antes de recolocar o serviço em uso.
5. Uma atualização malsucedida deve ser revertida no Git, mantendo o PVC. Antes de mudar versões de plugins ou do Jenkins, valide compatibilidade em um controlador isolado. A inicialização confere cada SHA-256 de `plugins.lock` antes de usar o cache.

Os alertas acompanham indisponibilidade por 10 minutos, fila não vazia por 15 minutos e mais de 28 horas sem backup agendado bem-sucedido.

## Entrega do Orblivio

O controlador recebe três jobs sob demanda. `orblivio-release` coordena o corte, `orblivio-verify` executa os testes básicos em um pod e `orblivio-image` gera a imagem candidata no ECR. Apenas o pai tem etapas de produção. A integração por PR e push fica sem polling de PRs do produto e sem anotações de retry. O webhook da biblioteca continua independente.

### Ativação manual da plataforma

O controlador e todos os agentes Jenkins rodam no cluster. A única compilação externa usa um executor Windows temporário do GitHub Actions. A VPN continua necessária para abrir a interface administrativa. Após o envio do recibo de Docker, a execução independe do computador e do túnel do operador. O Jenkins não recebe um kubeconfig de administrador.

1. Integre a [aplicação](https://github.com/KAeHM/comunidades/blob/main/docs/qa-delivery.md), o [CLI GitOps](https://github.com/KAeHM/comunidades-infra/blob/main/docs/orblivio-jenkins.md) e a [biblioteca](https://github.com/KAeHM/jenkins-shared-library) antes da configuração do controlador. Confirme o SHA fixado em `controller.yml` na história da main da biblioteca. Após squash ou rebase refaça o pin. Confirme que a produção está saudável e sincronizada com o GitOps e que o histórico corresponde ao digest em execução. Mudanças de infraestrutura, segredos e migrações continuam manuais.
2. Antes do merge da plataforma, execute `python3 -B ops/check-jenkins.py` e `kubectl kustomize clusters/contabo/apps > /dev/null`. Confira o contexto e a fila vazia. A Application do Jenkins sincroniza automaticamente a main e pode recriar o controlador. Reserve a janela de manutenção. O AppProject precisa permitir o novo namespace `ci-release` antes da sincronização dos agentes.
3. Provisione o namespace e as identidades de [release.yaml](../platform/jenkins/release.yaml) do mesmo corte. Aplique separadamente `kubectl --context personal-contabo apply -f ops/orblivio-release-read.yaml` como operador. Os três pares de Role e RoleBinding ficam fora do projeto Jenkins. Eles permitem somente ler a aplicação Argo, o Deployment, os pods da produção e dois Services de topologia. Os tokens projetados são renovados pelo kubelet. Para a autenticação do GitHub e dos canais, use as identidades abaixo. Confira a validade de cada credencial antes de ativar o modo correspondente.
4. Integre a plataforma na janela manual. Confirme o controlador saudável, zero executores permanentes, o SHA da biblioteca e as duas clouds. Confira se o nó legado foi removido e se os agentes internos conectam diretamente ao Service. A rota externa `/wsagents/` permanece bloqueada. Execute `library-source` uma vez para registrar o SCM.
5. Use `validar` com o SHA e um recibo verdadeiro de `pnpm ci:docker`. Para testar os três builds sem enviar imagem ao ECR, selecione `compilar`. Confira os hashes Android e Windows, o ID do Actions, a camada web e o segundo gate da main. Repita o mesmo corte para validar a retomada sem outro runner. O modo `preparar` envia a imagem ao ECR. O modo `publicar` modifica produção. Ambos ficam fora desse ensaio.
6. Após os testes, retire as tarefas locais `Orblivio-Windows-Release` e `Orblivio-Renovar-Kubernetes`, o acesso legado de `orblivio-windows-check` e as autorizações individuais usadas apenas pelo agente. Antes disso, preserve a custódia e o backup dos pacotes. Não copie arquivos DPAPI para o cluster. A infraestrutura de VPN ainda serve ao operador.

### Credenciais e armazenamento de ci-release

Use Secrets externos ou selados para o namespace exato. Nunca versionar valores abertos. O contêiner `jnlp` não recebe as montagens privadas. Cada Secret GitHub App contém `client-id`, `installation-id` e `private-key.pem`. Use instalações distintas e conceda somente as permissões da tabela. A biblioteca solicita tokens de instalação por repositório com [permissões reduzidas](https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/generating-an-installation-access-token-for-a-github-app).

| Perfil que exige o acesso | Secret | Conteúdo ou permissão |
| --- | --- | --- |
| Todos os coordenadores | `orblivio-git-read` | Contents read em comunidades e comunidades-infra. |
| Compilar e preparar | `orblivio-actions` | Actions write em comunidades para [despachar o workflow](https://docs.github.com/en/rest/actions/workflows#create-a-workflow-dispatch-event) e obter o artefato da mesma execução. |
| Compilar e preparar | `orblivio-desktop` | `update.pem` com a chave Ed25519 vigente, conferida contra as chaves públicas no app. |
| Compilar e preparar | `orblivio-registry` | Arquivo AWS `credentials` com perfil default somente para consulta do ECR, conforme o CLI GitOps. O ensaio não faz consultas ao ECR. |
| Somente pod Android | `orblivio-android` | `upload.keystore`, `password` e `android-sdk-license` já aceita. A chave deve corresponder ao certificado da Play. |
| Publicar, além do preparo | `orblivio-git-write` | Contents write somente em comunidades-infra para o commit de promoção. |
| Publicar | `orblivio-argo` | `token` de projeto `proj:comunidades:release` para GET e sync de comunidades-prod. |
| Publicar | `orblivio-downloads` | Arquivo AWS `credentials` de distribuição para o prefixo desktop do bucket e a invalidação CloudFront. |

Para a Play use [federação de identidade do Kubernetes](https://docs.cloud.google.com/iam/docs/workload-identity-federation-with-kubernetes) no Google Cloud. Configure o emissor do cluster, as chaves públicas atualizadas, o público permitido `orblivio-play` e uma condição restrita a `system:serviceaccount:ci-release:orblivio-promotion`. Autorize a geração de token só para `orblivio-play-release@orblivio.iam.gserviceaccount.com` e a faixa interna do produto. No ConfigMap `orblivio-play`, a chave `audience` contém o nome completo `//iam.googleapis.com/projects/NUMERO/locations/global/workloadIdentityPools/POOL/providers/PROVEDOR`. A aplicação só solicita esse token durante a distribuição. Acompanhe a validade e a rotação das credenciais AWS, do Argo e das chaves dos Apps.

O volume `orblivio-releases` é local ao worker-1, separado do workspace e do armazenamento temporário de imagens. Monitore o espaço, mantenha cópia privada dos comprovantes e pacotes e verifique a restauração antes de eliminar a contingência. O backup de jenkins-home não cobre esse volume. O job serializa as entregas. O Android recebe um pod separado, sem token da API nem montagem do volume. A memória máxima dos dois pods soma 10 GiB e o armazenamento efêmero soma 59 GiB. Prefira executar sem outra carga pesada no worker.

### Funcionamento e reversão

O construtor em Kubernetes recebe o SHA e a árvore da main. A camada web/API passa ao publicador por um PVC privado. O publicador roda sem checkout da aplicação, verifica o hash e publica no ECR por digest. A verificação de imagem, o histórico e a sincronização restrita ao Deployment são executados pelo [CLI de promoção](https://github.com/KAeHM/comunidades-infra/blob/main/docs/orblivio-jenkins.md). Se a main avançar ou houver mudança de infraestrutura, interrompa a entrega e confira a nova revisão.

Para suspender a entrega, desabilite o job pai e confirme que as execuções terminaram. Preserve os pacotes e o registro do último digest. Para restaurar a plataforma, reverta o conjunto consistente de biblioteca, configuração e jobs em janela manual. Jobs removidos do Job DSL podem permanecer no disco, confira quais estão ativos. A reversão do produto segue o registro de produção no GitOps.

### Instalação e recuperação

1. Crie a stack `contabo-orblivio-ecr` em eu-central-1 com `aws/orblivio/ecr.yaml` e CAPABILITY_NAMED_IAM. Aplique a infraestrutura de acesso pelo Argo. Na primeira instalação execute `python3 ops/bootstrap-orblivio-ecr.py` no contexto personal-contabo com SSO e kubeseal. Versione apenas os dois SealedSecrets. Em restauração, confira o controlador de selagem e as chaves IAM antes de reutilizá-los.
2. O CronJob `ci-system/orblivio-ecr-refresh` renova a cada 6 h os [tokens regionais do ECR](https://docs.aws.amazon.com/AmazonECR/latest/userguide/registry_auth.html), válidos por 12 h. Para testar, crie um Job a partir do CronJob e confira a anotação `ci.kaehm.dev/refreshed-at` dos três destinos. A conta de serviço só pode atualizar os Secrets nomeados. QA e produção recebem leitura em `orblivio-ecr`. Apenas o contêiner de ferramentas do publicador monta `ci-build/orblivio-publisher`. Para girar cada chave IAM crie a segunda chave, sele-a no mesmo nome e namespace, reconcilie, teste o Job e os acessos, depois desative e remova a antiga.
3. Mantenha a base imutável correspondente a `resources/orblivio/runtime.json` da biblioteca no mesmo repositório ECR. Ao atualizar Node ou FFmpeg, publique uma nova versão da base, confira o digest, atualize o contrato da biblioteca e fixe o novo commit no controlador. Imagens com tag são preservadas. Confira os achados da varredura, a retenção e o custo de armazenamento antes de cada lote.
