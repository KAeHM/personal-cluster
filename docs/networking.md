# Rede

## Escolha atual — WireGuard

Uma malha privada `10.70.0.0/24` conecta os quatro peers. K3s usa `wg0` como `node-ip`, `advertise-address` e `flannel-iface`. O desenho não adiciona custo mensal.

| Nó | Endereço WireGuard |
| --- | --- |
| `cp-1` | `10.70.0.11` |
| `cp-2` | `10.70.0.12` |
| `cp-3` | `10.70.0.13` |
| `worker-1` | `10.70.0.21` |

O add-on Contabo Private Networking não foi contratado.

## Firewalls Contabo

- `personal-k8s-control-plane` está em `cp-1` e `cp-2`.
- `personal-k8s-edge` está em `cp-3` e `worker-1`.
- Ambos aceitam TCP 22 somente do CIDR administrativo configurado no painel.
- Ambos aceitam UDP 51820 somente dos quatro IPv4 públicos das VPS.
- Apenas o firewall de borda aceita TCP 80 e 443 de qualquer IPv4.
- O firewall de borda também aceita UDP 7882 (`Comunidades WebRTC UDP`) e TCP 7881 (`Comunidades WebRTC TCP`) de qualquer IPv4 para a mídia do piloto Comunidades, executada no `worker-1`. Regras confirmadas como ACTIVE no painel em 29/10/2026; os demais acessos foram preservados.
- Todo o restante do tráfego de entrada é descartado.

Se o IP público administrativo mudar, atualize a regra `Admin SSH` nos dois firewalls antes de abrir uma nova sessão.

O Comunidades oferece TURN/TLS pela porta 443 existente: Traefik termina TLS por SNI em `turn-comunidades.kaehm.dev` e encaminha para 5349 internamente. Não abrir 5349 nem a faixa de relay no firewall público. O Ingress que mantém DNS/certificado de TURN usa somente o entrypoint `web`, para não interceptar a rota TCP de mídia no `websecure`. Testes de quatro clientes com duas telas, webcam e áudio sintéticos passaram com TURN obrigatório e conexão direta sem TURN; tráfego UDP bidirecional foi observado no worker. TCP 7881 aceitou conexão externa, sem teste de mídia com ICE/TCP obrigatório. Configuração e evidências detalhadas ficam no repositório privado `KAeHM/comunidades-infra`.

## Portas internas

O gateway de QA usa `wg-qa` no cp-1, com pares individuais e UDP 51821. O
DNS privado atende em `10.203.8.53`. O HTTPS de `qa.kaehm.dev` usa
`10.203.8.10:443`. O gateway traduz somente esse destino para a porta
30443 da interface privada do cp-3 e mantém a origem do dispositivo.
O enlace IPIP entre os nós percorre `wg0` com MTU 1400. O cp-3 usa as duas
rotas de retorno individuais. A lista de origem do Ingress fica no GitOps
da aplicação. A porta 30443 permanece fechada nos firewalls da Contabo.

A Application `ingress` instala o ponto de entrada `qaprivate` e o Service
`traefik-qa-private` com `externalTrafficPolicy: Local`. As rotas sem ponto
de entrada explícito continuam usando os pontos existentes. A rota web do QA
precisa indicar `qaprivate` explicitamente. Se o cp-3 ficar sem uma réplica
local do Traefik, o caminho privado fica indisponível.

Nos dois nós, `ops/qa-vpn-route.sh` é instalado como
`/usr/local/sbin/qa-vpn-route` e gerenciado por `ops/qa-vpn-route.service`.
No gateway, `ops/qa-vpn-gateway.nft` corresponde à tabela exclusiva
`qa_testers`. Para retirar o enlace, desative a unidade nos dois nós e
reverta o Service e a entrada privada pelo GitOps. Valide o acesso pelo
perfil e o HTTP 403 externo usando a candidata vigente.

Entre os nós pela malha WireGuard:

- TCP 6443 para os servidores K3s.
- TCP 2379-2380 entre os três membros etcd.
- UDP 8472 entre todos os nós para Flannel VXLAN.
- TCP 10250 entre todos os nós para kubelet/metrics-server.

Nenhuma dessas portas internas é liberada nos IPs públicos. A API Kubernetes local é acessada pelo túnel SSH de `ops/kube-tunnel.ps1`.
