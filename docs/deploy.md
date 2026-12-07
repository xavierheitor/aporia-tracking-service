# Deploy e operação

Este procedimento sobe **um gateway e um worker** da mesma revisão, com PostgreSQL 16/PostGIS. O caminho abaixo serve para homologação em host novo. Para produção, defina o banco e a rede da instalação, valide a restauração de backup e conclua a homologação com o firmware físico. A publicação fornecida pelo projeto escuta em loopback no host.

## 1. Identificar o ambiente

Execute a partir da raiz do checkout aprovado. O exemplo usa Docker com Compose, Maven com JDK 25, cliente `psql` e um shell com as variáveis da instalação. Registre a revisão e verifique se o checkout corresponde ao artefato a implantar.

```sh
git status --short
git rev-parse HEAD
mvn -version
docker compose version
```

| Configuração | Onde se aplica |
| --- | --- |
| `TRACKING_DB_URL`, `TRACKING_DB_USER`, `TRACKING_DB_PASSWORD` | Gateway e worker. A senha é obrigatória. Ao executar no host, defina a URL explicitamente. O exemplo de desenvolvimento usa porta 5437. |
| `TRACKING_TCP_BIND`, `TRACKING_TCP_PORT` | O listener da JVM usa por padrão `0.0.0.0:5500`. A publicação Docker do host é uma configuração separada. |
| `TRACKING_PROTOCOL`, `TRACKING_TCP_SESSION_IDLE_SECONDS` | Padrões `auto` e `180`. O modo automático atende Suntech e Teltonika na mesma porta. |
| `TRACKING_DISPATCH_OWNER_FILE` | Obrigatório no host: arquivo persistente exclusivo do emissor, com diretório existente. O Compose configura `/app/runtime/dispatch-owner`. |
| `FLYWAY_URL`, `FLYWAY_USER`, `FLYWAY_PASSWORD` | Usadas pelo processo de migração. A URL deve alcançar o banco a partir de onde o Maven é executado. |

O Compose lê as variáveis do shell ou do arquivo local `.env`. Prepare-o a partir de `.env.example` se ainda não existir, proteja-o no host e forneça as credenciais do ambiente. Para produção, use o mecanismo de segredos da instalação. Nos contêineres, a URL JDBC vem de `TRACKING_CONTAINER_DB_URL`. A JVM iniciada diretamente no host usa `TRACKING_DB_URL`. [Compose da aplicação](../compose.yaml) · [Exemplo de ambiente](../.env.example)

## 2. Preparar PostgreSQL e a rede

**Com banco já provisionado**, confirme que a aplicação alcança o endereço interno, que o operador alcança a administração e que o servidor tem os arquivos de extensão `postgis` e `btree_gist`. A migration V2 habilita as extensões com `CREATE EXTENSION IF NOT EXISTS`; use uma credencial de migração com os privilégios necessários, ou peça ao administrador para preparar as extensões.

**Em homologação local nova**, use o perfil `dev` do [Compose da aplicação](../compose.yaml). Em volume vazio, o PostgreSQL cria o banco `aporia_tracking` e o usuário configurado. A imagem inclui PostGIS; a migration V2 habilita a extensão no banco alvo.

```sh
docker compose --profile dev -f compose.yaml up -d --build --wait
docker compose --profile dev -f compose.yaml exec -T postgres sh -c 'psql -X -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT current_database(), current_user"'
```

O projeto `aporia-tracking-service` cria a rede `aporia-tracking-service_backend` e o volume `aporia-tracking-service_postgres-data`. A porta de desenvolvimento no host é 5437; a instância de testes usa 15437. As credenciais de inicialização só são aplicadas a um volume vazio.

**Instalação anterior com dados:** antes da troca, identifique o banco realmente usado pelos processos e seus volumes com `docker ps` e `docker inspect --format '{{json .Mounts}}' NOME_DO_CONTAINER`. Instalações anteriores podem ter usado outras portas (por exemplo, 55432 a 55434); confirme a porta e o nome reais antes de migrar. Confira o nome do banco, o histórico Flyway e as contagens no destino escolhido. Para migrar, interrompa a escrita, faça um backup com `pg_dump -Fc`, restaure em um banco novo e confira extensões, histórico e contagens antes de redirecionar os serviços. O novo nome de projeto cria armazenamento independente. Preserve o volume antigo para recuperação. Para continuar usando o banco atual, configure sua rede externa e a URL JDBC interna nos serviços.

## 3. Construir a imagem e selecionar a rede

```sh
export TRACKING_RELEASE_IMAGE="aporia-tracking-java:$(git rev-parse HEAD)"
docker build -f docker/java/Dockerfile -t "$TRACKING_RELEASE_IMAGE" .
app() { docker compose --profile app -f compose.yaml "$@"; }
app config --quiet
app config --images
```

A imagem selecionada vale para gateway, worker e monitor. O endereço interno padrão é `jdbc:postgresql://postgres:5432/aporia_tracking`. Para outro servidor ou outro banco, configure `TRACKING_CONTAINER_DB_URL` e ajuste a rede `backend` no Compose.

## 4. Aplicar o schema e iniciar

Para uma atualização, registre a imagem anterior, faça um backup recuperável e pare os processos da versão anterior antes das migrations, especialmente qualquer gateway que transmita comandos. Preserve o volume do emissor. Em uma instalação nova, siga diretamente para a conferência do destino.

Com o cliente `psql` configurado para o banco alvo, confira explicitamente banco, usuário e endereço. No exemplo local, o operador usa a porta **5437 no host**. Os contêineres usarão a porta **5432 na rede Docker**.

```sh
psql -X -h 127.0.0.1 -p 5437 -U tracking_admin -d aporia_tracking \
  -c 'SELECT current_database(), current_user, inet_server_addr(), inet_server_port()'

export FLYWAY_URL=jdbc:postgresql://127.0.0.1:5437/aporia_tracking
export FLYWAY_USER=tracking_admin
# Forneça FLYWAY_PASSWORD pelo ambiente do operador.
mvn flyway:info
mvn flyway:migrate
mvn flyway:validate
mvn flyway:info
```

Em banco novo, o Compose inicializa o administrador com `TRACKING_ADMIN_DB_USER` e `TRACKING_ADMIN_DB_PASSWORD`. Em volume existente, use o administrador real (por exemplo, `tracking`) também no Flyway. A alteração do Compose preserva os usuários já cadastrados.

Depois das migrations, conecte o psql como administrador ao banco da aplicação. Na primeira instalação dos logins, execute o bloco abaixo em sessão interativa. Informe senhas distintas nos prompts e configure os mesmos valores em `TRACKING_GATEWAY_DB_PASSWORD` e `TRACKING_WORKER_DB_PASSWORD`. Para instalações atualizadas, crie logins novos, exclusivos dos serviços. Se já existirem, confira titularidade, privilégios e associações de roles antes de reutilizá-los.

```sql
CREATE ROLE tracking_gateway LOGIN;
CREATE ROLE tracking_worker LOGIN;
\password tracking_gateway
\password tracking_worker
```

Aplique os grants a partir da raiz do repositório. O script pode ser reaplicado. Use o schema da aplicação (por padrão, `public` com CREATE restrito ao proprietário, padrão de bancos novos do PostgreSQL 16). Em bancos atualizados, verifique também privilégios herdados de PUBLIC antes de liberar os logins. Cada um deve retornar falso para `has_schema_privilege(current_user,'public','CREATE')` e `has_function_privilege(current_user,'approve_device_discovery(uuid,uuid)','EXECUTE')`. Na execução direta da JVM, injete o par `TRACKING_DB_USER` e `TRACKING_DB_PASSWORD` do serviço correspondente.

```sh
psql -X -1 -v ON_ERROR_STOP=1 -h 127.0.0.1 -p 5437 -U tracking_admin -d aporia_tracking -f docker/postgres/runtime-grants.sql
```

Confira a aplicação bem-sucedida até V13 para esta revisão. O gateway e o worker pressupõem o schema instalado. A imagem da aplicação empacota o serviço com os testes pulados no estágio Docker; execute a suíte em banco de teste antes de promover a revisão. [Primeiros passos e testes](primeiros-passos.md)

```sh
app up -d gateway worker monitor
app ps
app logs --tail=80 gateway worker monitor
```

Procure `Tracking TCP Gateway listening` e `Aporia Tracking Worker started`. A primeira mensagem informa o bind interno. Para conectar um equipamento físico, defina `TRACKING_PUBLISH_ADDRESS` com o **endereço privado alcançável pelo rastreador** e recrie o gateway e configure o firewall e a rota da APN/VPN. Confira o mapeamento efetivo com `app port gateway 5500`. No Compose fornecido, `127.0.0.1:5500` aceita somente conexões locais ao host.

## 5. Verificar o fluxo com dados

Use um equipamento de homologação, configure-o para a porta publicada, localize sua pendência e aprove-a no tenant de teste. Para obter posição, associe o equipamento a um ativo com vigência que cubra o instante da leitura. Em seguida, observe **uma nova conexão** e envie um quadro com posição válida. [Descoberta e aprovação](gateway-tcp.md)

Em uma sessão administrativa de `psql` conectada ao destino, substitua os dois UUIDs pelos do ensaio. As consultas abaixo permitem distinguir uma falha de rede, de ingestão ou de processamento sem exibir o payload.

```sql
\set tenant 'UUID_DO_TENANT'
\set device 'UUID_DO_DISPOSITIVO'

SELECT status, attempts, error_code, received_at, available_at
FROM raw_packets
WHERE tenant_id = :'tenant'::uuid AND device_id = :'device'::uuid
ORDER BY received_at DESC LIMIT 10;

SELECT recorded_at, received_at, reading_index
FROM positions
WHERE tenant_id = :'tenant'::uuid AND device_id = :'device'::uuid
ORDER BY received_at DESC LIMIT 10;
```

| Sintoma | Onde verificar |
| --- | --- |
| Equipamento não aparece na fila | IP e porta vistos pelo rastreador, bind publicado, modo de protocolo e logs do gateway. Para Teltonika, o login precisa ser seguido de um lote válido. |
| Aprovado, mas sem recepção bruta | Reconexão, cadastro habilitado e acesso JDBC do gateway. |
| Pacotes ficam `pending` | Logs do worker, `available_at` e `error_code`. Para `ASSIGNMENT_NOT_FOUND`, confira a vigência da associação no horário registrado pelo aparelho. |
| Pacote `processed` sem posição nova | Confira se há fix válido, se o quadro era apenas presença/resposta ou se os bytes já foram processados. |
| Serviço reinicia sem conectar ao banco | Confira a URL dentro do Compose, a rede externa e as credenciais. `localhost` dentro do contêiner aponta para a interface de loopback do próprio contêiner. |

## 6. Propriedade do dispatcher e recuperação de versão

O dispatcher é parte obrigatória do gateway. No host, configure `TRACKING_DISPATCH_OWNER_FILE` com um caminho persistente cujo diretório já exista e seja gravável pelo processo. Ausência, caminho vazio, conteúdo inválido, arquivo indisponível ou bloqueio já adquirido impedem a inicialização. Não existe fallback sem dispatcher. No Compose, o caminho `/app/runtime/dispatch-owner` já está configurado e pertence ao volume `gateway-runtime`, preparado para UID 10001 pela imagem.

Cada réplica exige seu próprio arquivo e volume persistente, com bloqueios POSIX locais. Não compartilhe um volume entre emissores ativos. Preserve o UUID e o volume nas recriações e atualizações. Comandos Suntech CMD/PRG válidos e autorizados são retransmitidos sem classificação por tipo. A consulta de firmware mantém a dispensa de autorização individual existente. O cliente da futura API é responsável pelos efeitos operacionais do comando enviado.

Antes desta atualização, pare os gateways anteriores, faça backup recuperável, confirme banco e usuário e aplique as migrations incrementais V11, V12 e V13 com o procedimento da seção 4. Não altere migrations antigas. Reaplique `runtime-grants.sql` com `psql -1 -v ON_ERROR_STOP=1`: ele confere privilégios efetivos e falha caso encontre concessões antigas ou herdadas incompatíveis. O operador deve investigar e corrigir a origem desses privilégios antes de iniciar o gateway. O script não revoga silenciosamente permissões herdadas.

Para voltar o binário, exporte em `TRACKING_RELEASE_IMAGE` a tag anterior **compatível com o schema instalado**, confirme com `app config --images` e recrie os serviços. A troca da imagem preserva as migrations aplicadas. Se a versão anterior exigir outro schema, faça recuperação coordenada a partir de um backup validado em instância isolada. Antes de reativar comandos após restauração, reconcilie as tentativas em curso com o emissor original encerrado. Preserve o arquivo e o volume de propriedade entre recriações.


O arquivo de propriedade requer um sistema de arquivos local com bloqueios POSIX. Preserve o mesmo arquivo enquanto houver uma instância emissora ativa. Se ele for perdido, confirme o encerramento do emissor original e reconcilie as tentativas em `transmitting` antes de retomar o envio.

Para monitorar a instalação, acompanhe a idade do pacote pendente mais antigo, comandos vencidos ainda em fila e crescimento de `delivery_unknown`. Os logs do dispatcher identificam tenant, dispositivo, comando e tentativa. Faça backup com `pg_dump -Fc`, guarde uma cópia protegida fora do host e ensaie a restauração com `pg_restore --exit-on-error` em uma instância isolada. Antes de expurgar comandos, considere que apagar o registro também libera sua chave idempotente.

## Capacidade para 200 rastreadores

Com 200 equipamentos enviando uma posição por minuto, a entrada média é de 3,33 posições por segundo. Se os relógios estiverem alinhados ou a rede voltar depois de uma interrupção, várias leituras podem chegar juntas. Use como primeiro critério de capacidade que uma rajada de 200 posições seja persistida antes da próxima rodada de 60 segundos.

O ensaio optativo usa um gateway, um worker e PostgreSQL/PostGIS em schema isolado. Abre 200 conexões TCP em loopback, uma por equipamento Suntech cadastrado, e envia três rodadas em intervalos de um minuto pelos mesmos sockets. Para cada rodada exige uma posição histórica e um evento por recepção, 200 últimas posições e todos os pacotes processados na primeira tentativa. O tempo registrado vai do início dos envios até a observação das posições confirmadas no banco, com consulta a cada 100 ms. O teste normal de integração cobre os protocolos; esta medição de capacidade usa um quadro STT por posição.

Com as três variáveis de conexão do banco de testes configuradas conforme os [primeiros passos](primeiros-passos.md), execute:

```sh
TRACKING_TEST_FLEET=200 mvn -Plint '-Dtest=GatewayCommandCycleIT#processesTwoHundredDevicesEveryMinute' test
```

No ensaio local de 23/11/2026 em macOS ARM64, JVM 27 com alvo de compilação Java 25 e PostgreSQL/PostGIS de testes, as três rodadas levaram 1,76 s, 1,57 s e 1,37 s. Foram verificadas 600 posições e 600 eventos, com todos os pacotes processados na primeira tentativa. Esta medição curta cobre o envio sincronizado em conexões locais, com o dispatcher habilitado e sem comandos enfileirados.

Na validação de 07/12/2026 com Java 25.0.5.1, o mesmo teste passou com rodadas de 1,02 s, 0,72 s e 0,53 s: 600 posições e 600 eventos reconciliados, sem pacotes restantes ou retentativas. O ensaio usa loopback e não substitui homologação física nem dimensionamento em produção.

**Operação inicial:** um gateway, um worker e o banco. Observe a fila em vários instantes, inclusive durante o pico. A consulta abaixo mede apenas pacotes que já podem ser processados. Retentativas programadas para o futuro ficam fora dessa contagem.

```sql
SELECT count(*) AS prontos,
       now() - min(available_at) AS espera_do_mais_antigo
FROM raw_packets
WHERE status = 'pending' AND available_at <= now();
```

Se a espera cresce de um minuto para o outro, verifique erros de processamento e saturação do PostgreSQL. Havendo capacidade no banco, é possível subir um segundo consumidor com `docker compose --profile app -f compose.yaml up -d --scale worker=2 worker` e comparar o tempo de drenagem. Réplicas na mesma máquina aproveitam capacidade disponível, mas compartilham o risco de indisponibilidade do host.

Em operação contínua são **288.000 posições por dia**, ou **8,64 milhões em 30 dias**. Quando cada posição válida chega em um pacote único, crescem também as tabelas de recepções, mensagens, posições e eventos, além de seus índices. Meça o espaço real com uma amostra representativa para definir retenção, espaço de backup e margem para WAL. Para fechar o dimensionamento, repita o ensaio no hardware de homologação e inclua o perfil real de reconexão, lotes armazenados offline e indisponibilidade do banco.

## Gateways atrás do mesmo IP

Configure um balanceador TCP com IP e porta estáveis, verificação de saúde TCP e um timeout de inatividade superior ao intervalo esperado entre mensagens. Distribua os gateways por hosts distintos para tolerar a queda de um host. Uma conexão permanece no gateway que a aceitou. Após uma queda, o equipamento precisa abrir outra conexão para que o balanceador o encaminhe a uma réplica saudável.

Todas as réplicas devem usar o mesmo PostgreSQL primário. Para atender comandos em qualquer réplica, configure cada uma com seu próprio arquivo de proprietário em volume persistente exclusivo. Uma réplica adicional deve iniciar com um volume vazio para gerar seu próprio UUID. Somente a substituta de uma instância encerrada deve reutilizar o volume dela. O Compose fornecido publica uma porta fixa e define um volume de proprietário por projeto. Para usar o mesmo manifesto Compose em vários hosts, execute um projeto por host, configure o endereço publicado para o balanceador e aponte todos para o mesmo banco. Em um único host, atribua a cada réplica um projeto, um volume e uma porta de publicação próprios.

Na primeira implantação da V10, pare os gateways antigos, aplique a migration pelo procedimento acima e suba as réplicas atualizadas. Um binário anterior ignora o identificador de sessão. Depois dessa atualização, para manutenção, retire a réplica da rotação, encerre o processo e deixe os equipamentos reconectarem ao IP habitual. Após a queda de um emissor em plena transmissão, outra réplica aceita a telemetria. Para liberar novos comandos para esse equipamento, recupere o emissor com o volume original e reconcilie a tentativa interrompida. O balanceador e o PostgreSQL também precisam de redundância para tolerar a perda desses componentes. [Coordenação entre réplicas](arquitetura.md#coordenação-entre-réplicas)

## Documentos relacionados

- [Índice da documentação](README.md)
- [Primeiros passos](primeiros-passos.md)
- [Arquitetura e fluxos](arquitetura.md)
- [Migrations e schema](migrations.md)
- [Observabilidade](observabilidade.md)
