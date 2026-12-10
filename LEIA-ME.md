# MotoComm 2.0: intercomunicador para moto

App Android para conversar com a garupa. Cada pessoa usa o próprio celular e o próprio fone. Os dois celulares se falam direto por **Wi-Fi Direct**, uma rede só entre os dois, sem roteador, sem internet e sem gastar dados. O Bluetooth fica só para o fone.

```
Fone do piloto ↔(BT) Celular do piloto ⟷ Wi-Fi Direct ⟷ Celular da garupa (BT)↔ Fone da garupa
```

## Novidades da versão 2.0

- Conexão por **Wi-Fi Direct** (padrão): menos atraso, porque o Bluetooth não precisa dividir o rádio entre o fone e o outro celular.
- **Código de 6 dígitos**: o piloto vê o código na tela e a garupa digita uma vez só. Não precisa mais parear os celulares.
- Botão para **desligar a otimização de bateria** direto no app.
- O modo **Bluetooth** antigo continua disponível como reserva.

## Usar no modo Wi-Fi Direct (recomendado)

1. Nos dois celulares: **Wi-Fi ligado** (não precisa conectar em rede nenhuma) e cada fone conectado no seu celular.
2. **Piloto:** toca em **PILOTO: AGUARDAR**. O código aparece na tela.
3. **Garupa:** toca em **GARUPA: CONECTAR COM CÓDIGO** e digita o código (só na primeira vez; depois ele já vem preenchido).
4. Bipe nos dois e tela verde = conectado.

## O que o app faz

- Microfone sempre aberto: os dois falam ao mesmo tempo, como numa ligação
- Filtro de vento/ruído: só transmite quando a pessoa fala (ajustável)
- Reconecta sozinho se a conexão cair
- Funciona com a tela apagada (notificação com botão "Desligar")
- Bipe no fone quando conecta e quando desconecta
- Botão de mudo
- Modo econômico (8 kHz), para quando o áudio picota

## Como gerar o APK

### Opção A: pelo GitHub (não precisa instalar nada no PC)

1. Crie uma conta em github.com (se ainda não tiver) e um repositório novo, que pode ser privado.
2. Envie todos os arquivos desta pasta para o repositório (botão "Add file → Upload files"; arraste a pasta inteira, incluindo `.github`).
3. Abra a aba **Actions**. A compilação "Gerar APK" começa sozinha e leva uns 3 a 5 minutos.
4. Quando ficar verde, clique nela e baixe **MotoComm-apk** em "Artifacts". Dentro do zip está o `app-debug.apk`.

> Se a pasta `.github` não subir pelo navegador, crie pelo site o arquivo `.github/workflows/gerar-apk.yml` e cole o conteúdo dele.

### Opção B: pelo Android Studio (no PC)

1. Instale o Android Studio (gratuito).
2. Abra a pasta `MotoComm` com **File → Open**.
3. Espere o Gradle sincronizar (na primeira vez ele baixa o que falta).
4. Use **Build → Build APK(s)**. O arquivo sai em `app/build/outputs/apk/debug/app-debug.apk`.
   Ou ligue o celular no cabo, com a depuração USB ativada, e aperte ▶ para instalar direto.

## Instalar nos dois celulares

1. Passe o `app-debug.apk` para os celulares (WhatsApp, Drive ou cabo).
2. Abra o arquivo. O Android vai pedir para **permitir instalar apps desta fonte**; permita.
3. Se o Play Protect avisar "app desconhecido", toque em **Instalar mesmo assim**. O aviso aparece porque o app não veio da loja.
4. Abra o MotoComm e libere **Bluetooth (dispositivos próximos)**, **Microfone** e **Notificações**.

## Primeira vez: parear os celulares (só uma vez)

1. Nos dois celulares, abra **Configurações → Bluetooth**.
2. Em um deles, procure o outro e toque para parear. Confirme o código nos dois.

## Usar na moto

1. Cada um conecta o **seu fone no seu celular** (como faz para ouvir música).
2. **Piloto:** abre o app e toca em **AGUARDAR CONEXÃO**.
3. **Garupa:** abre o app, toca em **CONECTAR AO OUTRO CELULAR** e escolhe o celular do piloto.
4. Os dois escutam um bipe e a tela fica verde. Pode guardar o celular e sair.
5. Para encerrar, toque em **DESLIGAR** no app ou na notificação.

Faça a conexão **antes de sair**, com a moto parada.

## Ajustes e problemas comuns

| Problema | O que fazer |
|---|---|
| O vento fica abrindo o microfone | Aumente o filtro de vento |
| Corta o começo ou o meio das frases | Diminua o filtro de vento |
| Áudio picotando ou robótico | Marque o "Modo econômico" nos dois e reconecte |
| "Fone não encontrado: usando o celular" | Confira se o fone está conectado; desligue e ligue o MotoComm |
| A garupa não conecta | O piloto precisa tocar em AGUARDAR primeiro; confira se os celulares estão pareados |
| O app para depois de um tempo com a tela apagada | Configurações → Apps → MotoComm → Bateria → **Sem restrições** |

**Sobre o fone multiponto:** se o seu fone estiver conectado em dois celulares ao mesmo tempo, deixe ele conectado **só no seu** enquanto usa o app, para o áudio não ir para o aparelho errado.

## Limitações

- No modo ligação, o Bluetooth usa áudio de qualidade de telefone. Voz fica clara, mas música não fica boa.
- Durante o uso, a música do celular para, porque o fone fica no modo ligação.
- Se entrar uma ligação de verdade, ela tem prioridade. Depois dela, toque em DESLIGAR e conecte de novo.
- Alcance: fica tranquilo na mesma moto. Entre duas motos funciona a uns 10 a 30 m, dependendo dos celulares.
