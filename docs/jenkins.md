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

O job [library-source](https://jenkins.kaehm.dev/job/library-source/) lê o Jenkinsfile da branch `main` com um token temporário do App. Execute-o uma vez após um bootstrap para registrar o SCM no Jenkins. O gatilho `githubPush` consulta a revisão ao receber o webhook e dispara o job se a branch mudou. O Jenkinsfile usa a versão fixada da biblioteca. Um push por si só não promove uma versão nova.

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

1. Revise o código da [biblioteca](https://github.com/KAeHM/jenkins-shared-library), integre preservando o SHA referenciado em `controller.yml` e confirme que o commit pertence à main. Se fizer squash ou rebase, atualize a referência antes de integrar a configuração da plataforma. Integre o [CLI do GitOps](https://github.com/KAeHM/comunidades-infra/blob/main/docs/orblivio-jenkins.md) e os [scripts da aplicação](https://github.com/KAeHM/comunidades/blob/main/docs/qa-delivery.md). Não solicite publicação durante a migração.
2. Valide a configuração com `python ops/check-jenkins.py` e confira a fila vazia. A Application do Jenkins sincroniza a main automaticamente e o Deployment recria o controlador. Programe essa integração para a janela manual de manutenção. Confirme os três jobs e o agente após a reinicialização. O controlador mantém zero executores e o TCP de agentes desligado. O App de código do produto tem acesso de leitura a `comunidades`.
3. Prepare uma conta dedicada no Windows x64, com acesso ao endereço privado pela VPN PC-QA permitida em `ingress.yaml`. O nome do agente é `orblivio-windows-release`, com um executor exclusivo e raiz `C:\Jenkins`. O WebSocket privado usa o caminho exato `/wsagents/`. O listener público permanece exclusivo do webhook. Não habilite acesso público ao agente nem use o computador de um desenvolvedor como executor genérico.
4. Configure JDK 21 para o agente, PowerShell 7, Node 24, pnpm 11.25.0, Git para Windows, Docker Linux, AWS CLI v2, kubectl, SDK e ferramentas de assinatura conforme o [guia dos clientes](https://github.com/KAeHM/comunidades/blob/main/docs/jenkins-native.md). A conta precisa de Git HTTPS não interativo, leitura da aplicação, escrita no GitOps, leitura privada no ECR, acesso à aplicação Argo e permissões de distribuição dos clientes. Configure a identidade Git de commit no perfil do agente. A chave de upload Android deve ser acessível nessa mesma conta. Configure identidade temporária para Play e distribuição Windows. Nunca registre segredos nos parâmetros do Jenkins ou nos repositórios.
5. Defina `ORBLIVIO_RELEASES` como pasta privada persistente fora do workspace, por exemplo `D:\Orblivio\releases`, com escrita restrita ao agente e backup dos pacotes aprovados. Use `ORBLIVIO_KUBECONFIG` para apontar para a identidade de implantação. Obtenha `agent.jar` na página privada do nó e use o comando WebSocket gerado pelo próprio Jenkins. Proteja o segredo individual do agente pela conta de serviço. Confirme no painel um executor conectado, o pin da biblioteca e a ausência de jobs de PR no Windows.
6. Use `validar` com SHA atual e recibo real de `pnpm ci:docker`. Esse modo não cria imagem nem publica. Depois de incrementar as versões, use `preparar` e confira os hashes. `publicar` é o pedido de entrega do corte no GitHub. Não há publicação em consequência do merge. A mudança operacional do cluster continua manual.

### Funcionamento e reversão

O construtor em Kubernetes recebe o SHA e a árvore da main. A camada web/API passa ao publicador por um PVC privado. O publicador roda sem checkout da aplicação, verifica o hash e publica no ECR por digest. A verificação de imagem, o histórico e a sincronização restrita ao Deployment são executados pelo [CLI de promoção](https://github.com/KAeHM/comunidades-infra/blob/main/docs/orblivio-jenkins.md). Se a main avançar ou houver mudança de infraestrutura, interrompa a entrega e confira a nova revisão.

Para suspender a entrega, desabilite o job pai e desconecte o agente. Preserve os pacotes e o registro do último digest. Para restaurar a plataforma, reverta o conjunto consistente de biblioteca, configuração e jobs em janela manual. Jobs removidos do Job DSL podem permanecer no disco, confira quais estão ativos. A reversão do produto segue o registro de produção no GitOps.

### Instalação e recuperação

1. Crie a stack `contabo-orblivio-ecr` em eu-central-1 com `aws/orblivio/ecr.yaml` e CAPABILITY_NAMED_IAM. Aplique a infraestrutura de acesso pelo Argo. Na primeira instalação execute `python3 ops/bootstrap-orblivio-ecr.py` no contexto personal-contabo com SSO e kubeseal. Versione apenas os dois SealedSecrets. Em restauração, confira o controlador de selagem e as chaves IAM antes de reutilizá-los.
2. O CronJob `ci-system/orblivio-ecr-refresh` renova a cada 6 h os [tokens regionais do ECR](https://docs.aws.amazon.com/AmazonECR/latest/userguide/registry_auth.html), válidos por 12 h. Para testar, crie um Job a partir do CronJob e confira a anotação `ci.kaehm.dev/refreshed-at` dos três destinos. A conta de serviço só pode atualizar os Secrets nomeados. QA e produção recebem leitura em `orblivio-ecr`. Apenas o contêiner de ferramentas do publicador monta `ci-build/orblivio-publisher`. Para girar cada chave IAM crie a segunda chave, sele-a no mesmo nome e namespace, reconcilie, teste o Job e os acessos, depois desative e remova a antiga.
3. Mantenha a base imutável correspondente a `resources/orblivio/runtime.json` da biblioteca no mesmo repositório ECR. Ao atualizar Node ou FFmpeg, publique uma nova versão da base, confira o digest, atualize o contrato da biblioteca e fixe o novo commit no controlador. Imagens com tag são preservadas. Confira os achados da varredura, a retenção e o custo de armazenamento antes de cada lote.
