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

## Verificações do Orblivio

O App privado KAeHM Jenkins CI é separado do login e da biblioteca. Está instalado nos repositórios atuais e futuros da conta. Para ativar um projeto novo, declare seu job e limite a emissão dos dois tokens ao repositório desse projeto. A chave em PKCS#8 e o ID ficam no SealedSecret jenkins-ci-app. Troque a chave no GitHub, sele novamente as duas entradas, verifique o novo acesso e só então revogue a anterior.

O controlador consulta a main e as PRs internas do titular com atividade a partir do início do piloto, inclusive rascunhos. A consulta ocorre 55 segundos após o fim da anterior. O job orblivio-verify recebe a identidade orb1 com número da PR (zero em main), base, head, commit integrado e árvore. A versão da biblioteca está fixada. A suíte do Orblivio dispõe de 55 minutos para executar e limpar a área de trabalho. O pod tem vida máxima de uma hora. O agente usa orblivio-source com leitura de conteúdo. Apenas o controlador usa orblivio-checks com escopo SYSTEM para registrar o Check no GitHub. O acesso do App ao conjunto de repositórios não habilita builds de outros projetos, de forks ou de autores externos.

O reconciliador conta revisões na fila e em execução, prioriza a main e depois as PRs com atualização mais antiga. Duas revisões distintas podem avançar ao mesmo tempo. Mesmo sem vagas, os Checks ativos continuam sendo atualizados. A validação da main depois do merge permanece independente da validação da PR.

O serviço interno `npm-cache.ci-system.svc.cluster.local:8083` armazena pacotes públicos do npm em disco local, com alvo de 3 GiB e descarte após 14 dias sem uso. Os agentes recebem os arquivos por HTTP interno e o pnpm verifica a integridade pelo lockfile. Metadados e atestações vão para o registro original por HTTPS. Para verificar o cache, repita um GET de um pacote conhecido a partir de um agente e confira `X-Cache: HIT`. Se o serviço não responder no início da instalação, o agente usa o npm diretamente. Um erro de integridade interrompe o build.

Uma atualização do controlador pode retomar uma execução com o prazo da biblioteca anterior. Se o prazo da última execução tiver se esgotado e ela tiver começado há menos de duas horas, a reconciliação pode repeti-la com o novo SHA da biblioteca. O job da biblioteca tem prioridade quando ambos estão nessa situação. O Orblivio exige também que a revisão ainda seja a atual e que o último Check corresponda ao build interrompido. Uma nova execução cria outro Check. Um cancelamento manual, uma reprovação de teste ou o mesmo SHA da biblioteca impedem a repetição automática.

Para solicitar uma repetição pelo cluster, consulte o resultado em `ci_status` no MCP do Nexo. Confirme a causa e o SHA antes da nova tentativa. Um operador do cluster pode anotar o pod do controlador no namespace `ci-system` com `ci.kaehm.dev/retry-orblivio` contendo somente o ID numérico do Check. O controlador lê a anotação pelo Downward API e aceita somente o último Check falho ou cancelado do próprio App, na revisão atual e com o build já encerrado. A anotação não permite escolher um comando, uma branch ou um resultado. A nova tentativa cria um Check com outro ID. Remova a anotação depois de confirmar a nova execução.

Para repetir pela VPN, abra o job pelo link do Check na VPN, copie REVISION do build e use Build with Parameters. A consulta só publica resultados para candidatos atuais. Se um Check ficar pendente, examine os logs do controlador por "CI reconciliation", os parâmetros, o acesso do App e a saúde da fila. O job de verificação não publica imagens ou releases. Para interromper o piloto, restaure primeiro o provedor anterior nos consumidores, depois reverta o GitOps e desabilite o job no controlador. O Job DSL pode preservar jobs no disco após remover sua declaração.

## Candidato web/API do Orblivio

O job `orblivio-image` é sob demanda. Confirme em `ci_status` do Nexo o último Check bem-sucedido da main e use a parte numérica do ID. Confira a árvore e a execução antes de anotar o pod. Remova a anotação quando o job entrar na fila. Aguarde até dois ciclos de consulta e a atualização do volume projetado.

```sh
kubectl --context personal-contabo -n ci-system annotate pod -l app=jenkins ci.kaehm.dev/image-orblivio="$CHECK"
kubectl --context personal-contabo -n ci-system annotate pod -l app=jenkins ci.kaehm.dev/image-orblivio-
```

Uma tentativa falha ou cancelada aceita `CHECK-ULTIMO_CHECK_DA_IMAGEM` na mesma anotação. A solicitação é ignorada se o Check de origem foi superado ou a imagem já foi publicada. O agente Node confere commit, árvore e Dockerfile contra o contrato da biblioteca e monta a camada. O job de imagem é serializado. O construtor entrega a camada por um PVC local de 1 GiB em `worker-1` e repassa o SHA-256 pelo Pipeline. O próximo construtor remove a camada anterior. O publicador monta o volume para leitura, rejeita links e verifica o tamanho e o hash antes de usar seu token ECR. O agente de PR não monta o volume. O PVC usa `WaitForFirstConsumer` e só é provisionado com o primeiro consumidor. O executor não extrai nem executa a aplicação. O Check `Jenkins / Orblivio image` registra o digest validado no ECR. A promoção usa o digest após aceite manual no Nexo. O Jenkins não possui credencial de deploy ou de escrita no Git.

### Instalação e recuperação

1. Crie a stack `contabo-orblivio-ecr` em eu-central-1 com `aws/orblivio/ecr.yaml` e CAPABILITY_NAMED_IAM. Aplique a infraestrutura de acesso pelo Argo. Na primeira instalação execute `python3 ops/bootstrap-orblivio-ecr.py` no contexto personal-contabo com SSO e kubeseal. Versione apenas os dois SealedSecrets. Em restauração, confira o controlador de selagem e as chaves IAM antes de reutilizá-los.
2. O CronJob `ci-system/orblivio-ecr-refresh` renova a cada 6 h os [tokens regionais do ECR](https://docs.aws.amazon.com/AmazonECR/latest/userguide/registry_auth.html), válidos por 12 h. Para testar, crie um Job a partir do CronJob e confira a anotação `ci.kaehm.dev/refreshed-at` dos três destinos. A conta de serviço só pode atualizar os Secrets nomeados. QA e produção recebem leitura em `orblivio-ecr`. Apenas o contêiner de ferramentas do publicador monta `ci-build/orblivio-publisher`. Para girar cada chave IAM crie a segunda chave, sele-a no mesmo nome e namespace, reconcilie, teste o Job e os acessos, depois desative e remova a antiga.
3. Mantenha a base imutável correspondente a `resources/orblivio/runtime.json` da biblioteca no mesmo repositório ECR. Ao atualizar Node ou FFmpeg, publique uma nova versão da base, confira o digest, atualize o contrato da biblioteca e fixe o novo commit no controlador. Imagens com tag são preservadas. Confira os achados da varredura, a retenção e o custo de armazenamento antes de cada lote.
