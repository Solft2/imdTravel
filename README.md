# IMDTravel

O IMDTravel é uma aplicação de reserva de passagens que integra o catálogo de
voos, o câmbio e o programa de fidelidade. Ela permite consultar um voo,
comprar uma passagem e consultar as vendas realizadas.

## Linguagem e framework

- **Linguagem:** Java 25.
- **Framework:** Spring Boot 4.1.2, com Spring WebMVC e Spring Actuator.
- **Gerenciador de dependências e build:** Apache Maven (por meio do Maven Wrapper).
- **Conteinerização:** Docker e Docker Compose.
- **Formato das APIs:** JSON sobre HTTP.

O projeto utiliza `RestClient` para comunicar-se com os serviços externos
`airlineshub`, `exchange` e `fidelity`. Um filtro gera ou propaga o
`X-Correlation-Id` entre as requisições e as vendas.

## Apresentação e relatório

- [Vídeo de apresentação do projeto](https://drive.google.com/file/d/1VxWPS4nCStK_hNWiRQMz5JWyJiInBi8-/view?usp=sharing)
- [Relatório IMDTravel (PDF)](<./Relatorio IMDtravel.pdf>)

## Prazo máximo das compras (P1)

As chamadas HTTP externas têm timeouts de conexão e leitura individuais,
configurados no serviço `imdtravel` pelo Compose:

| Variável | Padrão | Uso |
|---|---:|---|
| `HTTP_CONNECT_TIMEOUT_MS` | 100 ms | Limite para estabelecer cada conexão externa |
| `FLIGHT_READ_TIMEOUT_MS` | 900 ms | Leitura do catálogo de voos |
| `EXCHANGE_READ_TIMEOUT_MS` | 500 ms | Leitura da cotação |
| `SELL_READ_TIMEOUT_MS` | 1200 ms | Leitura da confirmação de venda (o `/sell` pode levar até 900 ms) |
| `FIDELITY_READ_TIMEOUT_MS` | 300 ms | Leitura da resposta do Fidelity |

Mesmo no pior caso, somando conexão e leitura de todas as quatro chamadas
sequenciais, o tempo de espera por dependências fica limitado a 3,3 s,
abaixo do teto de 5 s. O aplicativo rejeita configurações cujo orçamento
acumulado ultrapasse 4 s, reservando pelo menos 1 s para o processamento
interno. A venda continua sem retry: se a resposta do `/sell` não chega a
tempo, a aplicação responde com estado desconhecido (`200`), sem registrar uma
venda não confirmada. Se o Fidelity não confirmar o bônus, a compra continua
degradada enquanto a outbox reconcilia a entrega pelo ledger.

Os testes `RestClientConfigTest#stopsWaitingWhenReadTimeoutExpires`,
`#acceptsTimeoutsWithinTheFourSecondExternalBudget` e
`#rejectsTimeoutsThatExceedTheFourSecondExternalBudget` verificam o timeout de
leitura e o limite agregado. Esses limites cobrem espera nas dependências; não
são uma garantia contra pausas arbitrárias da JVM ou do armazenamento local.

## Compra degradada com dados em cache (P6)

O `/flight` e o `/convert` mantêm em memória a última resposta válida de cada
dado. Quando o catálogo demora ou a cotação falha/incorpora um valor fora de
`[5.00, 6.00]`, o IMDTravel reutiliza esse dado somente enquanto ele estiver
dentro da idade máxima configurada. Isso permite concluir a compra sem expor
valor inválido ou derivado de cotação inválida.

| Variável | Padrão | Uso |
|---|---:|---|
| `FLIGHT_FALLBACK_MAX_AGE_MS` | 30000 ms | Idade máxima aceita para preço/disponibilidade em cache |
| `EXCHANGE_FALLBACK_MAX_AGE_MS` | 30000 ms | Idade máxima aceita para cotação em cache |
| `EXCHANGE_INITIAL_RATE` | 5.50 | Cotação inicial segura usada se o processo iniciar sem cache |

O preço em cache é separado por voo e dia. O cache da cotação é global por
Exchange. Os dados rejeitados por idade não são usados. Quando há fallback,
a resposta da compra permanece com `degraded: true` e inclui
`flight-fallback` e/ou `exchange-fallback` em `degradations`.
Para voos, a idade começa quando a resposta válida é recebida; para câmbio, é
medida desde o `asOf` informado pelo Exchange, não desde a leitura local.
Configurar a idade máxima como `0` desativa o fallback daquele dado.

Se o processo iniciar sem cache, o IMDTravel possui dados locais seguros
de partida:

- O catálogo usa estes valores determinísticos, compartilhados com o
  AirlinesHub:

  | Variável | Padrão | Uso |
  |---|---:|---|
  | `CATALOG_FLIGHTS` | `IMD100,IMD200,IMD300` | Voos disponíveis no catálogo local |
  | `CATALOG_BASE_PRICES` | `350.50,420.50,510.50` | Preço-base correspondente a cada voo |
  | `CATALOG_PRICE_STEP_PER_DAY` | `12.25` | Variação diária determinística do preço |
  | `CATALOG_START_DATE` | `2026-12-01` | Primeiro dia do catálogo |
  | `CATALOG_DAYS` | `7` | Quantidade de dias no catálogo |
  | `CATALOG_SEATS` | `20` | Estoque inicial por voo/dia |

- O Exchange usa `EXCHANGE_INITIAL_RATE` como cotação inicial, limitado a
  `[5.00, 6.00]`.

Esses dados são registrados como fallback no mesmo instante em que são
utilizados e são rejeitados após `FLIGHT_FALLBACK_MAX_AGE_MS` ou
`EXCHANGE_FALLBACK_MAX_AGE_MS`. Isso cobre uma inicialização fria sem permitir
dados antigos além da idade máxima configurada.

## Fidelidade e entrega de bônus (P5)

Toda venda confirmada cria um registro persistente na outbox de bônus antes de
a aplicação tentar o crédito no Fidelity. Uma falha antes de estabelecer a
conexão, como conexão recusada ou nome do host ainda não resolvido, deixa o
bônus no estado `PENDING`; o scheduler tenta novamente até receber a
confirmação do serviço e então muda o estado para `COMPLETED`.

| Variável | Padrão | Uso |
|---|---:|---|
| `BONUS_PROCESSING_INITIAL_DELAY_MS` | 1000 ms | Primeira execução do scheduler após a inicialização |
| `BONUS_PROCESSING_INTERVAL_MS` | 30000 ms | Intervalo entre varreduras da outbox |
| `FIDELITY_READ_TIMEOUT_MS` | 300 ms | Tempo máximo de espera pelo crédito |

O registro por transação impede que uma venda repetida crie um segundo bônus.
O bloqueio do processamento e os estados persistentes impedem que o mesmo
registro seja enviado concorrentemente ou reenviado depois de concluído.
Um crédito só passa a `COMPLETED` se o Fidelity devolver uma confirmação válida
para o usuário esperado. Se o POST não tiver confirmação válida, a outbox passa
a `RECONCILING`; o scheduler consulta `GET /points` e procura o correlation ID
da venda. Se o crédito aparece exatamente uma vez, marca-o como concluído. Se
o Fidelity respondeu à consulta e o crédito não aparece, o scheduler marca o
registro `PENDING` e tenta o POST na próxima varredura, dando tempo para a
requisição anterior encerrar. Se a consulta falha ou retorna dados
inconsistentes, mantém o registro sem reenviar. Registros `UNKNOWN` antigos
que ainda têm a venda e seu correlation ID também passam por essa reconciliação;
registros sem esse identificador ou com créditos duplicados permanecem
`UNKNOWN` e não são reenviados.
Enquanto consulta o ledger, a compra informa `bonus-reconciling`; para os casos
não reconciliáveis, informa `bonus-unknown`.

Essa reconciliação usa o ledger por usuário do Fidelity e o correlation ID
propagado no POST. Ela resolve o cenário de conexão encerrada pela falha
`Crash`, sem reenviar às cegas uma operação que talvez tenha sido aplicada.
Falhas ambíguas que não podem ser reconciliadas pelo ledger continuam exigindo
intervenção; sem idempotência no Fidelity, não há retry seguro nesses casos.

## Falha rápida e recuperação automática (P7)

Cada operação externa tem um circuit breaker independente: `airlineshub-flight`,
`airlineshub-sell`, `exchange-convert` e `fidelity` (compartilhado por `/bonus`
e `/points`). Após falhas consecutivas, o circuito abre e rejeita novas chamadas
sem acessar a dependência. As chamadas em andamento são limitadas por um
bulkhead. Depois do período aberto, uma única chamada de sondagem é permitida:
uma resposta bem-sucedida fecha o circuito; uma falha o abre novamente.

O circuito não repete chamadas. Em particular, uma falha ambígua em `/sell`
continua seguindo a resposta honesta de P3/P4; se o circuito já estiver aberto,
o pedido é recusado antes de enviar `/sell`. Para `/flight` e `/convert`, os
clientes tentam primeiro o fallback P6 ainda válido. Sem fallback válido, a
falha rápida retorna HTTP 503. O circuito expõe seu estado e contadores em
`GET /status`.

| Variável | Padrão | Justificativa |
|---|---:|---|
| `CIRCUIT_BREAKER_FAILURE_THRESHOLD` | 2 | Exige duas falhas consecutivas para tolerar uma falha isolada sem abrir o circuito |
| `CIRCUIT_BREAKER_OPEN_DURATION_MS` | 5000 ms | Evita novas chamadas durante a janela de recuperação e depois permite sondagem automática |
| `CIRCUIT_BREAKER_MAX_CONCURRENT_CALLS` | 4 | Limita o número de chamadas simultâneas por circuito |

`GET /status` não consulta as dependências; retorna estado, falhas consecutivas,
chamadas em andamento, total de chamadas, rejeições e tempo restante até a
próxima sondagem. A camada de circuito não fornece fallback nem cache; os
clientes usam os dados P6 ainda válidos quando o circuito rejeita uma chamada.
Sem dado dentro da idade máxima, a falha tipada do circuito resulta em HTTP 503.

## Rastreabilidade das propriedades P1–P7

Os nomes dos padrões abaixo seguem a lista de padrões da disciplina e a
referência bibliográfica indicada na especificação. Circuit Breaker é o
mecanismo implementado em P7; como esse nome não aparece na lista, sua
correspondência é descrita pelos padrões de controles protetivos e descarte de
carga.

| Propriedade | Estratégia / padrão adotado | Código | Evidência |
|---|---|---|---|
| **P1 – Prazo total** | **Limiar Realista (Realistic Threshold):** timeouts por chamada e orçamento agregado, com margem para processamento interno | [`RestClientConfig.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/config/RestClientConfig.java) | `RestClientConfigTest#stopsWaitingWhenReadTimeoutExpires`, `#acceptsTimeoutsWithinTheFourSecondExternalBudget`, `#rejectsTimeoutsThatExceedTheFourSecondExternalBudget`; `evidencias/testes-p2.sh` mede respostas com dependências pausadas e falhas injetadas |
| **P2 – Nenhum valor inválido** | **Verificação Completa de Parâmetros (Complete Parameter Checking):** validar a cotação em [5.00, 6.00] antes de vender; usar apenas fallback válido ou não vender | [`ExchangeClient.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/client/ExchangeClient.java), [`BuyTicketService.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/sales/BuyTicketService.java) | `ExchangeClientTest#rejectsRateBelowMinimum`, `#rejectsRateAboveMaximum`; `BuyTicketServiceTest#rejectsInvalidExchangeRateBeforeSellingOrRecording`; `evidencias/testes-p2.sh` |
| **P3 – No máximo um assento** | **Limite de Tentativas (Limit Retries):** não repetir `/sell` após resultado incerto; uma única tentativa evita consumir outro assento | [`BuyTicketService.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/sales/BuyTicketService.java) | `BuyTicketServiceTest#returnsUnknownSaleWhenSellCommunicationFailsWithoutRetryingOrRecording`, `#returnsUnknownSaleWhenSellConnectionClosesAfterTheSale`; `BuyTicketControllerTest#returnsOkWhenSaleOutcomeIsUnknown` |
| **P4 – Resposta honesta** | **Acknowledgement** e **Manipulador de Erros (Error Handler):** distinguir venda confirmada (`201`) de resultado desconhecido (`200`) e declarar degradações | [`BuyTicketController.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/controller/BuyTicketController.java), [`BuyTicketService.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/sales/BuyTicketService.java) | `BuyTicketControllerTest#returnsCreatedWhenSaleIsConfirmed`, `#returnsOkWhenSaleOutcomeIsUnknown`; `BuyTicketServiceTest#returnsPendingDegradationWhenBonusProcessingLeavesBonusPending`, `#reportsUnknownBonusAsUnknownDegradation` |
| **P5 – Fidelity não essencial** | **Trabalho Adiável (Deferrable Work)**, **Roll-Forward**, **Checkpoint** e **O que Salvar (What to Save):** persistir o bônus pendente e reconciliar pelo correlation ID antes de repetir entrega ambígua | [`PendingBonusRepository.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/sales/PendingBonusRepository.java), [`BonusProcessingService.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/sales/BonusProcessingService.java), [`FidelityClient.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/client/FidelityClient.java) | `FidelityClientTest#getsPointsLedgerForUser`, `BonusProcessingServiceTest#completesAmbiguousDeliveryWithoutResendingWhenLedgerContainsCorrelationId`, `#retriesAfterThePointsLedgerConfirmsAnAbruptlyClosedRequestWasNotApplied`; `evidencias/testes-p2.sh` |
| **P6 – Compra possível sob Tempo e Resposta** | **Atravessar os Transientes (Riding Over Transients)** e **Dado Marcado (Marked Data):** usar cache validado dentro da idade máxima e sinalizar a compra degradada | [`AirlinesHubClient.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/client/AirlinesHubClient.java), [`ExchangeClient.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/client/ExchangeClient.java), [`BuyTicketService.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/sales/BuyTicketService.java) | `AirlinesHubClientTest#doesNotUseExpiredCachedFlightFallback`, `ExchangeClientTest#doesNotUseRateWhoseSourceTimestampIsOlderThanMaxAge`, `BuyTicketServiceTest#completesWithCatalogAndExchangeFallbackData`; `evidencias/testes-p2.sh` |
| **P7 – Falha rápida** | **Controles Automáticos Protetivos (Protective Automatic Controls)**, **Descartar Carga (Shed Load)** e **Limiar Realista (Realistic Threshold):** implementar circuit breaker, sondagem half-open e limite de chamadas concorrentes | [`CircuitBreaker.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/resilience/CircuitBreaker.java), [`DependencyCircuitBreakers.java`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/resilience/DependencyCircuitBreakers.java) | `CircuitBreakerTest`; `GET /status`; `evidencias/testes-p2.sh` |

### Parâmetros de tolerância (P1–P7)

| Parâmetro | Padrão | Justificativa |
|---|---:|---|
| `HTTP_CONNECT_TIMEOUT_MS` | 100 ms | Falha rápida em conexão indisponível; aplicado a cada uma das quatro chamadas |
| `FLIGHT_READ_TIMEOUT_MS` | 900 ms | Limita a espera pelo catálogo; combinado com os demais, mantém a espera externa em 3,3 s |
| `EXCHANGE_READ_TIMEOUT_MS` | 500 ms | Cotação é uma leitura curta; falha antes de qualquer `/sell` se a resposta for inválida |
| `SELL_READ_TIMEOUT_MS` | 1200 ms | Acima do máximo normal de 900 ms; ao expirar, não repete o POST não idempotente |
| `FIDELITY_READ_TIMEOUT_MS` | 300 ms | Não deixa a integração opcional bloquear a compra além do orçamento |
| `BONUS_PROCESSING_INITIAL_DELAY_MS` | 1000 ms | Inicia a varredura logo após a inicialização do IMDTravel |
| `BONUS_PROCESSING_INTERVAL_MS` | 30000 ms | Intervalo entre retries pré-entrega e reconciliações do ledger do Fidelity |
| `CIRCUIT_BREAKER_FAILURE_THRESHOLD` | 2 | Evita abrir o circuito por uma falha isolada e limita a sequência de chamadas quando a falha persiste |
| `CIRCUIT_BREAKER_OPEN_DURATION_MS` | 5000 ms | Mantém a dependência protegida por uma pausa curta antes da sondagem half-open |
| `CIRCUIT_BREAKER_MAX_CONCURRENT_CALLS` | 4 | Limita chamadas em andamento mesmo antes de atingir o limiar de falhas |

P2 usa os limites contratuais do Exchange (5.00 e 6.00); P3 não configura
retry de `/sell` porque o AirlinesHub não oferece idempotência; P4 usa status
HTTP e degradações explícitas. `RestClientConfig` rejeita timeouts individuais
não positivos e qualquer orçamento agregado acima de 4 s. Os clientes tratam
falhas tipadas do circuito como candidatos ao fallback P6, sem transformar
falhas de dependência em sucesso para o circuito.

## Equipe

Trabalho realizado em colaboração por:

- Arthur Eric Torres Galvão
- Samuel Victor
- Jorge William

## Catálogo de voos

O catálogo utilizado pelo serviço `airlineshub` possui, por padrão, os voos:

| Voo | Preço-base em USD |
| --- | ---: |
| IMD100 | 350,50 |
| IMD200 | 420,50 |
| IMD300 | 510,50 |

Os demais parâmetros padrão do catálogo são:

- **Data inicial:** 2026-12-01.
- **Horizonte:** 7 dias a partir da data inicial.
- **Assentos por voo e dia:** 20.
- **Acréscimo de preço por dia:** USD 12,25.

Assim, o preço de cada voo varia conforme o dia da viagem. Os valores podem
ser alterados pelas variáveis de ambiente `CATALOG_FLIGHTS`,
`CATALOG_BASE_PRICES`, `CATALOG_PRICE_STEP_PER_DAY`, `CATALOG_START_DATE`,
`CATALOG_DAYS` e `CATALOG_SEATS` no arquivo `docker-compose.hub.yml`.

## Testes realizados

### Testes unitários

A suíte Maven cobre a inicialização da aplicação, a configuração do cliente
HTTP, a propagação do ID de correlação e a comunicação com os serviços externos.
Os casos incluem:

- carregamento do contexto da aplicação;
- criação e limpeza do contexto de correlação;
- reutilização de um `X-Correlation-Id` recebido e geração de UUID;
- propagação do ID de correlação nas chamadas HTTP;
- consulta e venda no `airlineshub`, incluindo conflito por falta de assentos;
- circuit breakers, abertura, recuperação e rejeição rápida de chamadas;
- cotação válida e rejeição de valores inválidos do `exchange` antes da venda;
- fallback por cache, validação de idade e integração do fallback com circuito
  aberto;
- timeout individual e validação do orçamento agregado de chamadas externas;
- resposta honesta para venda desconhecida e degradação explícita do bônus;
- persistência, retry pré-entrega e reconciliação do bônus pelo correlation ID.

Para executar os testes unitários:

```bash
cd imdtravel
./mvnw test
```

### Testes funcionais

O script `testes-p1.sh` verifica o sistema executando requisições reais ao
`GET /health`, `POST /buyTicket` e `GET /sales`. Os testes conferem:

- saúde dos quatro serviços;
- compra bem-sucedida e redução correta do estoque;
- registro da venda e conversão entre USD e BRL;
- crédito de pontos no programa de fidelidade;
- geração e propagação do ID de correlação;
- estabilidade do preço e da cotação;
- fallback de voo e câmbio, idade máxima e degradações declaradas;
- respostas `400`, `404` e `409` para pedidos inválidos, inexistentes ou sem
  assentos;
- esgotamento concorrente sem estoque negativo;
- testes funcionais saudáveis da Parte 1 e comportamento dos fluxos cobertos
  pelo script fornecido.

Os testes funcionais não dependem do sistema estar vazio: selecionam pares
voo/dia disponíveis e comparam os estados antes e depois de cada operação.

Da raiz do repositório, suba o ambiente e execute os testes. Os scripts
localizam automaticamente `docker-compose.hub.yml`:

```bash
docker compose -f docker-compose.hub.yml up -d --wait --build
bash ./evidencias/testes-p1.sh
```

Para reiniciar o ambiente apagando os dados persistidos antes do teste:

```bash
bash ./evidencias/testes-p1.sh --reiniciar
```

O teste opcional `--com-falhas` de `testes-p1.sh` faz parte do script da Parte
1; para validar as estratégias de tolerância a falhas da Parte 2, use o runner
específico abaixo.

### Cenários de falha da Parte 2

`evidencias/cenario.sh` é o observador de cenários fornecido para executar
várias compras sob uma falha e comparar assentos consumidos, vendas registradas
e bônus creditados. Ele aceita `normal`, sem injeção, ou um dos quatro cenários:

| Parâmetro | Valor usado nos relatórios | Significado |
|---|---:|---|
| Compras por cenário | 5 | Quantidade padrão |
| `INTERVALO` | 1 s | Tempo entre disparos |
| Voo/data | `IMD200` / `2026-12-05` | Par usado em todas as execuções |
| `normal`: falha | nenhuma (`p=0`, `ttlSec=0`) | Linha de comparação sem injeção |
| `tempo`: `p` / `ttlSec` | 1 / 3 s | Falha de Tempo em `GET /flight` |
| `omissao`: `p` / `ttlSec` | 1 / 5 s | Omissão em `POST /sell` |
| `resposta`: `p` / `ttlSec` | 1 / 0 s | Resposta inválida em `GET /convert` |
| `crash`: `p` / `ttlSec` | 1 / 10 s | Crash em `POST /bonus` |
| Imagens de dependência | `IMAGE_TAG=parte2` | Serviços com injeção de falhas |

Execute da raiz do repositório, um cenário por vez:

```bash
bash ./evidencias/cenario.sh normal
bash ./evidencias/cenario.sh tempo
bash ./evidencias/cenario.sh omissao
bash ./evidencias/cenario.sh resposta
bash ./evidencias/cenario.sh crash
```

Para salvar uma saída por cenário na pasta da versão FAULT-TOLERANT:

```bash
set -o pipefail
bash ./evidencias/cenario.sh normal \
  | tee evidencias/parte2-fault-tolerant/resultados-fault-tolerant-normal.txt
bash ./evidencias/cenario.sh tempo \
  | tee evidencias/parte2-fault-tolerant/resultados-fault-tolerant-tempo.txt
bash ./evidencias/cenario.sh omissao \
  | tee evidencias/parte2-fault-tolerant/resultados-fault-tolerant-omissao.txt
bash ./evidencias/cenario.sh resposta \
  | tee evidencias/parte2-fault-tolerant/resultados-fault-tolerant-resposta.txt
bash ./evidencias/cenario.sh crash \
  | tee evidencias/parte2-fault-tolerant/resultados-fault-tolerant-crash.txt
```

O script recria os três serviços de dependência (reiniciando o estoque), ativa
somente a falha escolhida, reinicia o IMDTravel para limpar conexões e cache DNS,
dispara as compras para o mesmo voo/data/usuário e imprime o balanço e os logs
correlacionados. Por padrão, desliga a falha ao terminar; `MANTER=1` mantém a
falha ligada. As variáveis `INTERVALO` e `MANTER` podem ser definidas no
ambiente. A saída é texto, não CSV.

O script não reconstrói o container do IMDTravel. Para executar sobre a versão
FAULT-TOLERANT, suba o Compose a partir da raiz do repositório, com as imagens
de dependência da Parte 2:

```bash
IMAGE_TAG=parte2 docker compose -f docker-compose.hub.yml up -d --wait --build
```

Para repetir a medição da BASELINE, execute os comandos a partir da raiz do
repositório e use o snapshot `fe9152e` (código Part 1 com
Compose e `cenario.sh` já preparados) num worktree separado. A tag `IMAGE_TAG`
seleciona as imagens das dependências; o código do IMDTravel é sempre compilado
localmente pelo Compose:

```bash
MAIN_REPO="$(pwd)"
git worktree add ../imdtravel-baseline fe9152e
cd ../imdtravel-baseline
IMAGE_TAG=parte2 docker compose -f docker-compose.hub.yml up -d --wait --build
mkdir -p "$MAIN_REPO/evidencias/parte1-baseline"
set -o pipefail
bash ./cenario.sh normal | tee "$MAIN_REPO/evidencias/parte1-baseline/resultados-baseline-normal.txt"
bash ./cenario.sh tempo | tee "$MAIN_REPO/evidencias/parte1-baseline/resultados-baseline-tempo.txt"
bash ./cenario.sh omissao | tee "$MAIN_REPO/evidencias/parte1-baseline/resultados-baseline-omissao.txt"
bash ./cenario.sh resposta | tee "$MAIN_REPO/evidencias/parte1-baseline/resultados-baseline-resposta.txt"
bash ./cenario.sh crash | tee "$MAIN_REPO/evidencias/parte1-baseline/resultados-baseline-crash.txt"
```

Os relatórios já coletados estão em `evidencias/parte1-baseline/` e
`evidencias/parte2-fault-tolerant/`. Cada versão tem um trecho dos logs
correlacionados em sua subpasta `logs/`; esses trechos também aparecem no fim
da saída completa de cada execução.

### Testes de tolerância a falhas da Parte 2 (P1–P7)

O script `testes-p2.sh` é um teste separado do script fornecido da Parte 1.
Ele pausa e injeta falhas nos serviços para verificar os limites de resposta
(P1), uso exclusivo de uma cotação válida quando o Exchange retorna um valor
inválido (P2/P6), ausência de retry de uma venda ambígua (P3), resposta
explícita para esse resultado (P4), entrega única do bônus após a recuperação
do Fidelity (P5), fallback do catálogo lento com idade limitada (P6) e falha
rápida com recuperação automática do Circuit Breaker (P7). Em falha de P5,
imprime logs recentes do IMDTravel para ajudar no diagnóstico.

Execute da raiz do repositório com o Docker Compose disponível:

```bash
bash ./evidencias/testes-p2.sh
```

Para registrar também a saída integral do runner:

```bash
set -o pipefail
bash ./evidencias/testes-p2.sh 2>&1 \
  | tee evidencias/parte2-fault-tolerant/resultados-testes-p2.txt
```

O runner recria os containers durante os cenários e, ao terminar, tenta deixá-
los com as falhas desativadas. Ele não remove o volume persistente de vendas.
No cenário P5, depois que o Fidelity se recupera, o runner recria o serviço sem
a falha contínua (`p=1`) e reinicia o IMDTravel para limpar o cache DNS; assim,
o retry pendente pode testar a entrega após a recuperação real do serviço.
No cenário P7, pausa o AirlinesHub, verifica que o circuito abre sem ultrapassar
o limite de chamadas, retoma o serviço e confirma que uma sondagem posterior
fecha o circuito e permite uma compra.
