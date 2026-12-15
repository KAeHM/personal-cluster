# Jenkins na Contabo

O controlador executa uma réplica em `cp-1`, com volume local de 10 GiB e zero executores. O Argo CD reconcilia a Application `jenkins` a partir de [platform/jenkins](../platform/jenkins). O arquivo `controller.yaml` descreve o Deployment e o armazenamento. O `controller.yml` configura o Jenkins via JCasC. Os jobs são declarados em `jobs.groovy`.

## Acesso

Conecte o dispositivo administrativo à VPN privada de QA. [Jenkins](https://jenkins.kaehm.dev/) deve resolver para `10.203.8.10` pelo DNS `10.203.8.53`. A entrada `qaprivate` permite somente a origem do dispositivo administrativo. O certificado vale também nas duas bordas públicas, que devolvem 404 para a interface. O painel [Jenkins · CI pessoal](https://grafana.kaehm.dev/d/jenkins-contabo) mostra a fila, o estado do controlador, os agentes e o último backup agendado.

O login inicial é local, com cadastro fechado e uma única conta administrativa. A senha está no Secret `jenkins-local`, campo `LOCAL_ADMIN_PASSWORD`, no namespace `ci-system`. Reservar a leitura ao administrador do cluster. A troca para OAuth e o webhook público requerem uma instalação verificada do GitHub App privado. Até lá, o acionamento é manual.

Ao reconstruir o gateway do cp-1, inclua as duas linhas abaixo em `/etc/wireguard/qa-dns.conf`, preservando as entradas existentes. Valide com `dnsmasq --test --conf-file=/etc/wireguard/qa-dns.conf` antes de reiniciar `qa-vpn-dns.service`. Confira a resolução de QA e Jenkins.

```ini
host-record=jenkins.kaehm.dev,10.203.8.10
local=/jenkins.kaehm.dev/
```

## Verificar a plataforma

Para validar os manifests sem acessar o cluster, execute `python3 ops/check-jenkins.py` com PyYAML e kubectl. O teste também interpreta o YAML dos agentes dentro da configuração do Jenkins.

1. Execute [platform-smoke](https://jenkins.kaehm.dev/job/platform-smoke/) com um dos perfis. Confira `Finished: SUCCESS` e a remoção do pod.
2. Execute [library-smoke](https://jenkins.kaehm.dev/job/library-smoke/) para carregar a revisão fixada da biblioteca e rodar Python em um agente novo.
3. Em caso de fila, confira primeiro o estado do pod e a quota. Para uma imagem ainda ausente no worker, aguarde o download. O perfil Android é o maior.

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

O banco escuta em `127.0.0.1` e o agente recebe `DATABASE_URL`. Cada execução tem um pod com o workspace efêmero. A quota limita o conjunto a um pod, duas CPUs, 4 GiB de RAM e 15 GiB de armazenamento temporário. A classe `jenkins-disposable` tem prioridade negativa e não pode preemptar outras cargas. Os agentes rodam sem root, credenciais da API ou socket Docker. Os perfis não incluem assinatura, publicação de imagem, deploy, Windows ou macOS.

Autorize apenas código interno revisado. Um Jenkinsfile controla etapas e pode solicitar um pod pelo plugin Kubernetes. Trate quem pode alterar a pipeline como operador de CI. Antes de receber contribuições externas, isole a execução em outro ambiente. Não injete chaves de produção nos agentes.

## Biblioteca privada

A biblioteca `kaehm-ci` roda em sandbox. A versão é um SHA completo, sem substituição por Jenkinsfile. Durante o bootstrap, o Git lê um espelho somente para leitura em `127.0.0.1:8090`, dentro do pod. O conteúdo do repositório privado fica em um SealedSecret. Não existe Service para essa porta.

Para atualizar, revise o histórico da branch principal da biblioteca. O empacotamento inclui o histórico alcançável pela revisão. Em Linux com Python 3, Git, kubeseal e o certificado público do cluster, execute na raiz da plataforma usando os caminhos do operador.

```sh
git -C "$BIBLIOTECA" fetch origin main
git -C "$BIBLIOTECA" merge --ff-only origin/main
python3 ops/jenkins-library.py "$BIBLIOTECA" "$SHA_REVISADO" --cert "$CERTIFICADO"
kubectl kustomize platform/jenkins > /dev/null
git diff --stat
```

Entregue o SealedSecret, a referência do pacote e o SHA em uma única alteração. Após a reconciliação, verifique `library-smoke` e o SHA exibido no console. O job manual da plataforma funciona mesmo se a biblioteca precisar ser revertida.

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
