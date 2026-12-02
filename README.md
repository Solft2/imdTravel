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
venda não confirmada. Se o Fidelity não responde a tempo, a tentativa fica
registrada como ambígua na outbox e a compra responde degradada.

O teste `RestClientConfigTest#stopsWaitingWhenReadTimeoutExpires` usa um
servidor HTTP que demora a responder para verificar que o cliente interrompe a
espera ao atingir o timeout.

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

O preço em cache é separado por voo e dia. O cache da cotação é global por
Exchange. Os dados rejeitados por idade não são usados. Quando há fallback,
a resposta da compra permanece com `degraded: true` e inclui
`flight-fallback` e/ou `exchange-fallback` em `degradations`.

Se o processo iniciar sem cache, o IMDTravel possui dados locais seguros
de partida:

- O catálogo usa `CATALOG_FLIGHTS`, `CATALOG_BASE_PRICES`,
  `CATALOG_PRICE_STEP_PER_DAY`, `CATALOG_START_DATE` e `CATALOG_DAYS` para
  calcular o preço determinístico do par voo/dia.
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
O timeout ambíguo é registrado como `UNKNOWN`; nesse caso o código não faz
retry automático, evitando crédito duplicado porque o Fidelity não oferece
chave de idempotência. A falha prevista do cenário de crash é a conexão
recusada, que mantém o registro `PENDING` e permite o retry seguro.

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
- consulta da cotação no `exchange`.

Para executar os testes unitários:

```bash
cd imdtravel
./mvnw test
```

### Testes funcionais

O script `testes.sh` verifica o sistema executando requisições reais ao
`GET /health`, `POST /buyTicket` e `GET /sales`. Os testes conferem:

- saúde dos quatro serviços;
- compra bem-sucedida e redução correta do estoque;
- registro da venda e conversão entre USD e BRL;
- crédito de pontos no programa de fidelidade;
- geração e propagação do ID de correlação;
- estabilidade do preço e da cotação;
- respostas `400`, `404` e `409` para pedidos inválidos, inexistentes ou sem
  assentos;
- esgotamento concorrente sem estoque negativo;
- falha de fluxo opcional com o serviço de fidelidade temporariamente parado.

Os testes funcionais não dependem do sistema estar vazio: selecionam pares
voo/dia disponíveis e comparam os estados antes e depois de cada operação.

Para subir o ambiente e executar os testes:

```bash
docker compose -f docker-compose.hub.yml up -d --wait --build
./testes.sh
```

Para reiniciar o ambiente apagando os dados persistidos antes do teste:

```bash
./testes.sh --reiniciar
```

### Ponto de partida da Parte 2: medir falhas na versão base

O Compose usa as imagens `parte2` das dependências por padrão. As oito variáveis
`FAULT_*` são declaradas com valor `0`, portanto as falhas ficam desligadas
durante os testes funcionais habituais. Para executar os cenários isolados,
ligando uma falha por vez:

```bash
./cenario.sh | tee resultados-falhas.csv
```

O script baixa as imagens das dependências e reconstrói o container local do
IMDTravel automaticamente. Recria os containers necessários entre cenários,
mas preserva o volume de vendas. Ele mede duração e status HTTP da compra,
estoque e vendas antes/depois, além
da taxa, valores e pontos quando disponíveis. Os quatro cenários cobrem atraso
em `GET /flight`, omissão da resposta em `POST /sell`, taxa incorreta em
`GET /convert` e queda do Fidelity em `POST /bonus`. É esperado que a versão
base não tolere essas falhas; esta etapa mede os efeitos, sem alterar o
comportamento do IMDTravel.

O runner usa janelas curtas apropriadas ao tipo de falha: 3 s para `/flight`,
5 s para `/sell`, 0 para a resposta incorreta de `/convert` e 10 s para a queda
do Fidelity. `MAX_TIME` limita a espera do cliente; deve ser maior que o atraso
em `/flight`, e também limita a espera quando `/sell` omite a resposta:

```bash
MAX_TIME=5 ./cenario.sh | tee resultados-falhas.csv
```

Para executar sem injeção, use as imagens da Parte 1:

```bash
IMAGE_TAG=baseline docker compose -f docker-compose.hub.yml up -d --wait
```

O script legado pode também incluir o cenário de falha do serviço de fidelidade
temporariamente parado com:

```bash
./testes.sh --com-falhas
```
