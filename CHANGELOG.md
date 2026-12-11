# Histórico de versões do FamilyChat

Este histórico resume as melhorias e correções de cada versão publicada. Os detalhes técnicos de testes e implantação estão em [docs/OPERACAO.md](docs/OPERACAO.md).

## [1.9.0] - 2026-12-11

- **Novidades (Redesign Visual Android estilo Telegram Dark):**
  - **Interface redesenhada com cantos bem arredondados e mais respiro:** eliminados os botões e campos quadrados padrão do Android em toda a aplicação (`MainActivity.java`), adotando paleta escura inspirada no Telegram Night (`#0E1621`, `#0A111A`, `#17212B`, `#1E2C3A`, `#1B5E52`, `#182533`, `#36C9A4`) com botões em pílula/arredondados com ripple suave (`18–26dp`), campos de entrada com borda sutil (`18–20dp`) e diálogos com cantos de `24dp` (`showTracked`).
  - **Lista de conversas e telas de acesso mais limpas:** tela de login/cadastro/recuperação em card central arredondado (`26dp`), lista de conversas em cards respiráveis (`18dp`) com avatares circulares maiores (`54dp`) e badge de não lidas em pílula.
  - **Conversa e compositor flutuante estilo Telegram:** bolhas assimétricas bem arredondadas (`20dp` com cauda suave de `6dp`), separadores de data em pílula flutuante (`16dp`), citações internas (`12dp`), fotos com recorte arredondado (`16dp`), player de áudio com botão circular (`42dp`) e velocidade em pílula, reações arredondadas (`16dp`), chip em pílula para **Solicitar resposta** e compositor flutuante (`26dp`) com botões circulares de `48dp`.
  - **Configurações, telas de gestão e cartão central unificados:** **Configurações**, **Gerenciar família**, **Pedidos de resposta** e menus de ações agrupados em cards arredondados (`20dp`), e cartão central de alerta (`MessageService.java`) alinhado à nova paleta Telegram Dark (`26dp` com botões `18–20dp`).
- **Segurança, compatibilidade e melhorias:**
  - Mantidos integralmente o protocolo E2EE (`e2ee1`), o cofre Nível 2 em repouso, `FLAG_SECURE`, zero dependências externas em `app/build.gradle`, zero novas permissões em `AndroidManifest.xml` e compatibilidade com Android 8+ (`minSdk 26`).
  - Incorporados reforços de auditoria de segurança (`server/test_security_audit.py`) e atualização do cache do Service Worker para `familychat-shell-190`.
- **Validação:** 53 testes Python (incluindo suíte de auditoria de segurança), 12 testes Node/PWA/SW/CSP e interoperabilidade `Java <-> WebCrypto`, testes Java puros (`E2eeCryptoTest`, `ReminderPolicyTest`, `SyncPolicyTest`, `ChatPresentationTest`), compilação e lint de release Android (`0` erros e `0` warnings `NewApi`); APK assinado com o certificado original (`820880` bytes), backup pré-publicação verificado, contêiner saudável com `plaintext: 0` no cofre, backup local `.sqlite3.age` e cópia externa `offsite-backup.sh` validados, e `/health`, `/v1/version`, `sw.js` e APK conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação visual do novo layout Telegram Dark no aparelho Android físico (basta instalar o APK `1.9.0` por cima da `1.8.0`).

## [1.8.0] - 2026-12-11

- **Novidades (Nível 3 de Segurança — Criptografia Ponta a Ponta / E2EE):**
  - **Protocolo `e2ee1` 100% nativo e interoperável entre Android (API 26+) e PWA (WebCrypto):** cada aparelho/sessão gera um par de chaves `ECDH P-256` (`secp256r1`, SPKI DER 91 bytes) e publica apenas a chave pública (`POST /v1/keys/publish`, `GET /v1/keys`). Cada mensagem (texto, legenda, foto JPEG e áudio M4A) usa uma chave aleatória própria (`DEK` de 256 bits) com `AES-256-GCM` + AAD canônico (`sender`, `target`, `client_id`, tipo), envelopada via `ECDH P-256` efêmero + `HKDF-SHA256` para todos os aparelhos ativos dos participantes (grupo **Família**, 1:1 e multi-dispositivo).
  - **Chaves privadas protegidas no aparelho:** no Android, a chave privada fica cifrada em repouso pelo `AndroidKeyStore` (`family_e2ee_wrap`) em `no_backup/e2ee/` com gravação atômica; no PWA, fica armazenada como `CryptoKey` não-exportável (`extractable: false`) no `IndexedDB`, com limpeza automática ao sair da conta ou revogar a sessão.
  - **Defesa em profundidade e servidor cego ao conteúdo:** o servidor mantém a criptografia em repouso do Nível 2 por cima, mas deixa de enxergar o texto e as mídias das mensagens E2EE (nem mesmo decifrando o banco com a chave mestra do servidor).
  - **Código de Segurança (Safety Number):** conversas 1:1 e a tela **Configurações / Sobre** exibem códigos numéricos verificáveis (4 blocos de 5 dígitos) e a lista de aparelhos ativos para os familiares conferirem a autenticidade das chaves.
  - **Convivência sem quebra e recursos completos:** histórico legado preservado, fallback transparente enquanto algum familiar ainda atualiza da `<= 1.7.0`, aviso claro (*"🔒 Mensagem protegida em outro aparelho"*) para E2EE anteriores em um aparelho recém-conectado, busca híbrida (local em E2EE + servidor em legadas), além de suporte completo a edição, encaminhamento, citações, aviso fixado, fila offline idempotente e cartão de resposta rápida no Android.
- **Segurança, compatibilidade e melhorias:**
  - Esquema SQLite evoluído apenas com três tabelas satélites idempotentes (`device_keys`, `e2ee_messages`, `e2ee_envelopes`, com `ON DELETE CASCADE` em sessões e mensagens), zero `ALTER TABLE` nas tabelas existentes e reversão segura para a 1.7.0.
  - Validação estrita server-side de chaves SPKI P-256 (`SECP256R1`), limite de 256 envelopes por mensagem e restrição obrigatória aos participantes da conversa (`allowed_uids`, rejeitando terceiros com HTTP 400).
  - Zero dependências externas em `app/build.gradle`, zero novas permissões em `AndroidManifest.xml`, `E2eeCrypto.java` 100% Java puro e política CSP estrita preservada no PWA (`familychat-shell-180`, com `/app/e2ee.js` no Service Worker).
- **Validação:** 39 testes Python (incluindo validação SPKI P-256, cascade em revogação, envio/leitura/mídia/edição/encaminhamento/pin/delete/events/pending-replies E2EE, rejeição HTTP 400 para envelopes destinados a terceiros fora da conversa, busca ignorando ciphertext, backup verificado e prova de zero texto/mídia em claro no SQLite bruto e pós-cofre Nível 2), testes Java puros (`E2eeCryptoTest`, `ReminderPolicyTest`, `SyncPolicyTest`, `ChatPresentationTest`), suíte de interoperabilidade bidirecional real `Java <-> WebCrypto` (`tests/e2ee_interop.test.cjs` com UTF-8/emojis, mídia binária `E2E1`, Safety Numbers idênticos e rejeição de adulteração de AAD/ciphertext), testes do Service Worker (`familychat-shell-180`) + auditoria CSP estrita, validação E2E real no navegador entre 2 contas + 3º aparelho (Safety Number idêntico, busca local, aviso em novo aparelho, zero texto claro no SQLite pós-Nível 2 e 0 erros JS/CSP/HTTP 500), `assembleRelease` e `lintRelease` (0 erros e 0 warnings `NewApi`); APK assinado com o certificado original, backup pré-publicação verificado, contêiner saudável com `plaintext: 0` no cofre, backup local `.sqlite3.age` e cópia externa `offsite-backup.sh` validados, e `/health`, `/v1/version`, `/app/e2ee.js`, `sw.js` e APK conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação física em iPhone/Safari e Android (E2EE, Código de Segurança, `FLAG_SECURE`, aparelhos conectados, câmera direta, foto de perfil, digitando/gravando, botão flutuante, controle de mensagens, deslizar para responder, reações, exclusão, paginação, zoom, salvar fotos, gravação M4A, Web Push, emblema e cartão central) pendente.

## [1.7.0] - 2026-12-11

- **Novidades (Nível 2 de Segurança — Cofre Isolado e Criptografia em Repouso):**
  - **Cofre isolado de segredos (`server/vault.py`):** a chave mestra de 256 bits é carregada exclusivamente de arquivo somente leitura (`/run/secrets/familychat_master_key`, permissão `0400`, volume isolado fora de `/data`), com bloqueio explícito contra segredos em `.env` ou variáveis de ambiente (`FAMILYCHAT_MASTER_KEY`), validação estrita de permissões/entropia e derivação de 7 subchaves independentes via `HKDF-SHA256`.
  - **Criptografia autenticada em repouso no SQLite (`AES-256-GCM`):** mensagens (`messages.body`), anexos (`attachments.content`), fotos de perfil (`avatars.content`), chaves VAPID (`push_keys.pem`) e assinaturas de Web Push (`push_subscriptions.p256dh` e `auth`) passam a ser gravados cifrados em envelopes `fc1:`/`FC1\x00` com nonce único de 96 bits e vínculo de autenticação (AAD) por tabela, coluna e identificador do registro.
  - **Inicialização segura (*fail-closed*) e migração controlada:** tabela satélite `vault_meta` com validação de `key_id` e canário criptográfico no startup (recusando iniciar se a chave mestra faltar ou não corresponder), além dos comandos CLI `migrate-encryption` (migração idempotente em lotes com verificação de integridade antes e depois) e `encryption-status`.
  - **Busca em memória sobre dados cifrados:** `POST /v1/search` reescrito em 2 fases em memória (lotes de até 500 mensagens, paginação por keyset e limite de 30 req/min) preservando integralmente o isolamento entre conversas e a exclusão de mensagens apagadas.
  - **Indicador de proteção em *Sobre* (Android e PWA):** `/v1/me` expõe `encryption_at_rest`, exibindo em **Menu → Sobre** que os dados estão cifrados em repouso no servidor.
- **Segurança, compatibilidade e melhorias:**
  - Esquema SQLite evoluído apenas com a tabela satélite `vault_meta` (zero `ALTER TABLE` nas tabelas existentes), mantendo `backup` funcional sem exigir cofre ativo e compatibilidade total com os backups locais cifrados `age` (`.sqlite3.age`) e com a cópia externa `offsite-backup.sh`.
  - Zero novas permissões no `AndroidManifest.xml`, zero dependências externas em `app/build.gradle`, política CSP estrita preservada no PWA (`familychat-shell-170`) e `.gitignore`/`.dockerignore` reforçados contra vazamento de chaves.
- **Validação:** 37 testes Python (incluindo cofre HKDF/AES-256-GCM, bloqueio de chave em env, startup *fail-closed* sem chave e com chave errada, AAD contra troca entre registros, busca cifrada, migração idempotente e backup sem chave), testes do Service Worker (`familychat-shell-170`) e auditoria estática de CSP estrita, 174 verificações Java puras (`ReminderPolicyTest`, `SyncPolicyTest`, `ChatPresentationTest`), sintaxe JavaScript, validação ponta a ponta no navegador em banco isolado (envio e busca decifrada com armazenamento `fc1:` no SQLite bruto, indicador em *Sobre* e 0 erros JS/CSP/HTTP 500), compilação e lint de release Android (0 erros); APK assinado com o certificado original, backup pré-publicação verificado, migração criptográfica concluída com `plaintext: 0` nas 5 tabelas, backup local `.sqlite3.age` confirmado no startup, cópia externa `offsite-backup.sh` validada e endpoints/APK conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação física em iPhone/Safari e Android (proteção contra capturas `FLAG_SECURE`, aparelhos conectados, câmera direta, foto de perfil, digitando/gravando, botão flutuante, controle de mensagens, deslizar para responder, reações, exclusão, paginação, zoom, salvar fotos, gravação M4A, Web Push, emblema e cartão central) pendente; criptografia ponta a ponta (E2EE / Nível 3) permanece planejada para a próxima etapa.

## [1.6.0] - 2026-12-11

- **Novidades (Nível 1 de Segurança e Proteção de Acesso — Backend, Android e PWA):**
  - **Backups locais cifrados na VPS com chave pública `age`:** os backups automáticos gravados em `/data/backups` passam a ser cifrados na origem usando apenas a chave pública `age` (`/data/backup-recipient.pub`, arquivos `.sqlite3.age` com permissão `0600` e sem cópia `.sqlite3` residual em texto claro). A chave privada permanece exclusivamente fora da VPS, garantindo que o servidor gere backups íntegros sem conseguir abri-los. Mantida a compatibilidade total com a cópia externa criptografada (`offsite-backup.sh`).
  - **Limite de tentativas persistente no banco e proteção contra falsificação de IP:** o controle de tentativas de login, cadastro, recuperação e ações sensíveis agora persiste no SQLite (tabela satélite `rate_limits`, mantendo contadores mesmo após reinício do contêiner), armazenando apenas hashes SHA-256 dos identificadores (sem IP nem e-mail em claro) e validando `X-Forwarded-For` somente a partir de proxies privados confiáveis.
  - **Gestão individual de aparelhos conectados (Android e PWA):** a tela **Configurações** agora lista os aparelhos/sessões ativos da conta (`GET /v1/sessions`) com identificação amigável (`Este aparelho`, sistema/modelo e última atividade) e permite encerrar um aparelho específico (`POST /v1/sessions/revoke`) sem derrubar os demais, removendo automaticamente a assinatura de Web Push vinculada à sessão revogada.
  - **Proteção contra capturas de tela no Android (`FLAG_SECURE`):** ativada por padrão em toda a janela principal e diálogos do app (impedindo prints e ocultando o conteúdo na lista de aplicativos recentes), com interruptor **Proteger tela contra capturas** em **Configurações** e proteção sempre ativa na exibição de códigos de recuperação.
  - **Cabeçalhos HTTP extras de isolamento:** adicionados `Referrer-Policy: no-referrer`, `Cross-Origin-Opener-Policy: same-origin`, `Cross-Origin-Resource-Policy: same-origin` e `Permissions-Policy` em todas as respostas da API e do PWA.
  - **Senha mínima de 6 caracteres:** reduzido o tamanho mínimo de senha de 10 para 6 caracteres (até 128) no cadastro, na alteração e na recuperação de conta no backend, no PWA e no app Android.
- **Segurança, compatibilidade e melhorias:**
  - Esquema SQLite evoluído apenas com duas tabelas satélites idempotentes (`rate_limits` e `session_meta`), sem `ALTER TABLE` nas tabelas existentes, preservando compatibilidade com clientes anteriores e reversão segura para a 1.5.0.
  - Zero novas permissões no `AndroidManifest.xml`, zero dependências externas em `app/build.gradle`, `ChatPresentation.java` mantido 100% em Java puro e política CSP estrita preservada no PWA (`familychat-shell-160`).
- **Validação:** 33 testes Python (incluindo backup cifrado `age` com recusa de chave privada, rotação unificada, compatibilidade offsite, `rate_limits` persistente sem IP/e-mail em claro, anti-spoofing XFF, `/v1/sessions`, `/v1/sessions/revoke`, backfill legado, throttle e cabeçalhos HTTP), testes do Service Worker (`familychat-shell-160`) e auditoria estática de CSP estrita, 174 verificações Java puras (`ReminderPolicyTest`, `SyncPolicyTest`, `ChatPresentationTest`), sintaxe JavaScript, validação ponta a ponta no navegador com banco isolado sob CSP estrita (cabeçalhos HTTP, listagem e revogação individual de aparelhos conectados com `HTTP 401` na sessão encerrada, envio normal de mensagens e 0 erros JS/CSP/HTTP 500), compilação e lint de release (0 erros); APK assinado com o certificado original, backup pré-publicação verificado, primeiro backup automático `.sqlite3.age` confirmado na VPS, cópia externa `offsite-backup.sh` validada e todos os arquivos publicados conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação física em iPhone/Safari e Android (proteção contra capturas `FLAG_SECURE`, aparelhos conectados, câmera direta, foto de perfil, digitando/gravando, botão flutuante, controle de mensagens, deslizar para responder, reações, exclusão, paginação, zoom, salvar fotos, gravação M4A, Web Push, emblema e cartão central) pendente; criptografia em repouso dos campos do banco (Nível 2) e criptografia ponta a ponta (E2EE / Nível 3) permanecem planejadas para etapas futuras.

## [1.5.0] - 2026-12-11

- **Novidades (Fotos, perfil, fluidez e layout em telas grandes — Android e PWA):**
  - **Tirar foto direto da câmera:** ao tocar no botão `+` da conversa, agora há escolha direta entre **Tirar foto** e **Escolher da galeria**, reaproveitando a prévia com legenda opcional e a compressão automática (com correção de orientação EXIF e remoção de metadados como localização no Android e no PWA), sem exigir permissão `CAMERA` no Android.
  - **Foto de perfil privada da família:** cada integrante pode definir, trocar ou remover sua própria foto de perfil em **Configurações** (recorte quadrado, até 192 KB em JPEG), substituindo as iniciais na lista de conversas, no cabeçalho do chat individual e nas configurações, com retorno automático às iniciais quando não houver foto e download estritamente autenticado (nunca público).
  - **Aviso discreto de "digitando..." e "gravando áudio...":** o subtítulo da conversa mostra em tempo real quando outro familiar está digitando ou gravando uma mensagem de voz (em estado efêmero em memória no servidor, sem gravar no banco e sem gerar notificações push).
  - **Botão flutuante `↓` de novas mensagens:** ao rolar para cima lendo mensagens antigas (ou ao abrir uma busca/citação), aparece um botão flutuante `↓` no canto inferior direito que conta novas mensagens recebidas (`↓ 2`, até `↓ 99+`) sem roubar a posição de leitura e retorna suavemente ao final da conversa ao tocar.
  - **Centralização em telas grandes (desktop e tablet):** os campos de entrada (Entrar, Tenho um convite, Esqueci minha senha), configurações, lista de conversas e chat agora ficam centralizados com largura confortável em monitores e tablets largos no PWA e no Android, preservando o aproveitamento total da tela em celulares.
- **Segurança, compatibilidade e melhorias:**
  - Esquema SQLite evoluído apenas com a tabela satélite `avatars`, sem `ALTER TABLE` em tabelas existentes, preservando compatibilidade com clientes anteriores e reversão segura para a 1.4.0.
  - No Android, captura de foto implementada com `CaptureProvider` interno (zero dependências externas e zero novas permissões no `AndroidManifest.xml`), limpeza automática de arquivos temporários e cache de avatares limpo ao encerrar sessão.
  - No PWA (`familychat-shell-150`), mantida a política CSP estrita (zero estilos/scripts inline ou `innerHTML`) e carregamento autenticado de avatares via `blob:` URL com revogação de memória ao trocar conta ou foto.
- **Validação:** 29 testes Python (incluindo upload/download/remoção privada de avatar, limites/validação JPEG, backup/chaves estrangeiras e isolamento/TTL/limpeza de `typing` sem push), testes do Service Worker (`familychat-shell-150`) e auditoria estática de CSP estrita, 163 verificações Java puras (`ReminderPolicyTest`, `SyncPolicyTest`, `ChatPresentationTest`), sintaxe JavaScript, validação ponta a ponta no navegador com banco isolado sob CSP estrita (centralização em tela grande, seletor câmera/galeria, privacidade `401` do avatar sem header web, `typing` e botão flutuante `↓` sem pular scroll, 0 erros JS/CSP/HTTP 500), compilação e lint de release (0 erros); APK assinado com o certificado original, backup pré-publicação verificado e todos os arquivos publicados conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação física em iPhone/Safari e Android (câmera direta, foto de perfil, digitando/gravando, botão flutuante, controle de mensagens, deslizar para responder, reações, exclusão, paginação, zoom, salvar fotos, gravação M4A, Web Push, emblema e cartão central) pendente; criptografia ponta a ponta ainda não implementada.

## [1.4.0] - 2026-12-11

- **Novidades (Controle de mensagens — Android e PWA):**
  - **Editar mensagem (até 15 minutos):** o autor pode corrigir o texto de suas próprias mensagens ou a legenda de suas fotos em até 15 minutos após o envio, exibindo o selo discreto `· editada` e atualizando automaticamente citações, busca, lista de conversas, banner de aviso fixado e legenda no visualizador de fotos. Mensagens de voz permanecem não editáveis.
  - **Encaminhar mensagem (texto, foto e áudio):** qualquer mensagem não apagada pode ser encaminhada pelo menu de ações para o grupo **Família** ou para outro integrante ativo, exibindo o selo `↪ Encaminhada` sem revelar o remetente original. Em fotos e áudios, a cópia é feita diretamente no servidor (sem precisar baixar e reenviar o arquivo), garantindo que apagar a mensagem original não quebre a mídia encaminhada.
  - **Fixar aviso no topo da conversa:** tanto no grupo **Família** quanto nas conversas individuais, é possível fixar uma mensagem importante em um banner compacto no topo da tela (com autor, prévia, salto direto ao clicar e opção para desafixar). Se a mensagem fixada for editada, o banner atualiza; se for apagada, o banner some automaticamente.
  - **Responder mensagem do grupo no privado:** no menu de ações de uma mensagem recebida no grupo **Família**, a opção **Responder no privado** abre diretamente a conversa individual com o autor já vinculada à mensagem do grupo (`Família · <autor>`). Ao tocar nessa citação na conversa privada, o app leva de volta à mensagem original no grupo.
- **Segurança, compatibilidade e melhorias:**
  - Esquema SQLite evoluído apenas com três tabelas satélite idempotentes (`edited_messages`, `forwarded_messages` e `pinned_messages`), sem `ALTER TABLE` em tabelas existentes, preservando compatibilidade com clientes anteriores e reversão segura para a 1.3.0.
  - Barreira histórica de novos membros no grupo preservada também para avisos fixados, encaminhamentos e respostas do grupo no privado; validações estritas no servidor contra citações cruzadas indevidas, limite de 15 minutos, cota de mídia e idempotência de `client_id`.
  - Mantida a política CSP estrita no PWA (zero estilos/scripts inline ou `innerHTML`), a atualização incremental sem piscar fotos/cortar áudios (inclusive refletindo legenda editada ao abrir a foto) e zero novas permissões no Android.
- **Validação:** 27 testes Python (incluindo edição, encaminhamento com independência de mídia, aviso fixado com barreira histórica, resposta do grupo no privado e verificação de backup/chaves estrangeiras), testes do Service Worker (`familychat-shell-140`) e auditoria estática de CSP estrita, 125 verificações Java puras (`ReminderPolicyTest`, `SyncPolicyTest`, `ChatPresentationTest`), sintaxe JavaScript, validação ponta a ponta no navegador com banco isolado sob CSP estrita (edição de texto e foto, encaminhamento de mídia após deleção do original, fixar/desafixar/barreira histórica, resposta do grupo no privado e regressões de reações/swipe/guarda de borda, 0 erros JS/CSP/HTTP 500), compilação e lint de release (0 erros); APK assinado com o certificado original, backup pré-publicação verificado e todos os arquivos publicados conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação física em iPhone/Safari e Android (controle de mensagens, deslizar para responder, reações, exclusão, paginação, zoom, salvar fotos, gravação M4A, Web Push, emblema e cartão central) pendente; criptografia ponta a ponta ainda não implementada.

## [1.3.0] - 2026-12-09

- **Novidades (Responder qualquer mensagem — estilo WhatsApp no Android e no PWA):**
  - Agora é possível responder a qualquer mensagem não apagada da conversa, incluindo suas próprias mensagens, tanto em conversas individuais quanto no grupo Família.
  - Gesto de deslizar para a direita (swipe-to-reply) nas bolhas de mensagem no Android (com indicador circular `↩` e retorno tátil) e em telas de toque no PWA (com proteção de borda para não conflitar com o gesto de voltar do Safari iOS), além de botão discreto `↩` no cabeçalho da bolha no PWA e opção **Responder** liberada no menu de ações de qualquer bolha em ambas as plataformas.
  - Nova barra de prévia da resposta acima do campo de envio no Android e no PWA com faixa lateral em destaque, nome do autor (`Você` ou remetente), prévia do texto/foto/áudio clicável para pular à mensagem citada e botão explícito `×` para cancelar.
  - Citações dentro das bolhas agora exibem o nome de quem enviou a mensagem citada acima da prévia, preservando o salto clicável até a mensagem original e o isolamento histórico para membros novos no grupo.
  - Na tela **Solicitações de resposta** do PWA, o botão **Responder** dos pedidos pendentes agora abre a conversa já com o pedido selecionado na barra de resposta, alinhado ao Android.
- **Correções e melhorias:**
  - Limpeza automática da barra de resposta caso a mensagem citada seja apagada (localmente ou detectada na atualização periódica de 4 segundos), evitando tentativas de envio vinculadas a mensagens removidas.
  - Preservado o comportamento das respostas rápidas (`quick_reply`) restrito a solicitações de resposta recebidas e mantidos intactos o esquema SQLite, a retrocompatibilidade com versões anteriores e as permissões do Android.
- **Validação:** 22 testes Python (incluindo auto-resposta, isolamento entre conversas e de membros novos, metadados de citação e verificação de backup/chaves estrangeiras), testes de Service Worker (`familychat-shell-130`) e verificação estática de CSP estrita, 101 verificações Java (`ReminderPolicyTest`, `SyncPolicyTest`, `ChatPresentationTest`), sintaxe JavaScript, validação ponta a ponta no navegador com banco isolado sob CSP estrita (auto-resposta, swipe com guarda de borda, barra de prévia, citação clicável, tela de pedidos e limpeza automática ao apagar, 0 erros JS/CSP/HTTP), compilação e lint de release (0 erros); APK assinado com o certificado original, backup pré-publicação verificado e todos os arquivos publicados conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação física em iPhone/Safari e Android (deslizar para responder, reações, exclusão, paginação, zoom, salvar fotos, gravação M4A, Web Push, emblema e cartão central) pendente; criptografia ponta a ponta ainda não implementada.

## [1.2.0] - 2026-12-09

- **Novidades (Interação e navegação na conversa — Android e PWA):**
  - Reações rápidas com 6 emojis (`👍`, `❤️`, `😂`, `😮`, `😢`, `🙏`) exibidas em chips tocáveis abaixo da mensagem, com lista de quem reagiu e alternância direta pelo chip ou pelo menu de ações (toque longo na bolha no Android; botão `⋯` no PWA).
  - Menu unificado de ações na mensagem: copiar texto ou legenda de foto, responder (em mensagens recebidas) e apagar a própria mensagem para todos com confirmação, removendo anexos e reações e substituindo o conteúdo por `Mensagem apagada`.
  - Paginação real do histórico com o botão **Carregar mensagens anteriores** (até 500 mensagens carregadas na conversa), preservando a posição exata de rolagem e mantendo as mensagens antigas visíveis durante a atualização periódica de 4 segundos.
  - Citações clicáveis nas respostas: tocar na mensagem citada rola e destaca a mensagem original quando ela já está carregada, ou abre o trecho histórico ao redor com o botão **Voltar às mensagens recentes**.
  - Esquema SQLite expandido apenas de forma aditiva (novas tabelas `reactions` e `deleted_messages`), preservando compatibilidade com clientes 1.0.6/1.1.0, rotina de backup e reversão segura.
- **Correções:**
  - Garantida a limpeza completa de estados locais de áudio, salvamento de foto, paginação e referências de bolhas ao trocar de conversa ou encerrar sessão no Android.
  - Corrigida a limitação de leitura em lote (`/v1/ack`) para enviar confirmações apenas do lote recém-recebido (dentro do limite de 100 itens), evitando falhas em conversas paginadas com mais de 100 mensagens.
  - Garantida no PWA a preservação da rolagem ao reagir, apagar ou carregar mensagens antigas e o retorno limpo às últimas 100 mensagens contíguas ao sair de uma âncora de busca ou citação.
- **Validação:** 21 testes Python (incluindo reações, exclusão lógica, paginação e verificação de backup/chaves estrangeiras), testes de Service Worker (`familychat-shell-120`), 80 verificações Java (`ReminderPolicyTest`, `SyncPolicyTest`, `ChatPresentationTest`), sintaxe JavaScript, validação ponta a ponta no navegador com banco isolado sob CSP estrita (135 mensagens contíguas, preservação de rolagem, ações, reações, exclusão e saída de âncora sem erros), compilação e lint de release (0 erros); APK assinado com o certificado original, backup pré-publicação verificado e todos os arquivos publicados conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação física em iPhone/Safari e Android (reações, exclusão, paginação, salto para citação, zoom, salvar fotos, gravação M4A, Web Push, emblema e cartão central) pendente; criptografia ponta a ponta ainda não implementada.

## [1.1.0] - 2026-12-09

- **Novidades (Mídia e fluidez — Android e PWA):**
  - Fotos agora aceitam legenda opcional na prévia de envio, com busca por legenda, prévia formatada na lista de conversas e citações, visualizador em tela cheia com zoom (pinça, duplo toque e botões no Android; níveis de zoom e duplo toque no PWA) e opção para salvar a imagem no aparelho sem novas permissões no Android.
  - Player de áudio evoluído em ambas as plataformas com Play/Pause, barra de progresso arrastável, tempo decorrido/total e velocidade `1x`, `1.5x` e `2x`, preservado durante a atualização periódica de 4 segundos; adicionado cronômetro ao vivo na gravação de voz do PWA.
  - Mantida retrocompatibilidade completa com clientes 1.0.6 e sem alterações no esquema SQLite.
- **Correções:**
  - Corrigida a renderização periódica do PWA com reconciliação incremental e cache limitado de mídias por conta, evitando que fotos pisquem ou áudios sejam interrompidos no ciclo de atualização de 4 segundos, com limpeza completa ao trocar de conversa ou encerrar sessão.
- **Validação:** 18 testes Python, 6 cenários simulados de Service Worker (`familychat-shell-110`), 62 verificações Java, sintaxe JavaScript, validação ponta a ponta do PWA em Chromium com banco isolado sob CSP estrita, compilação e lint de release (0 erros); APK assinado com o certificado original, backup pré-publicação verificado e todos os arquivos publicados conferidos byte a byte via HTTPS.
- **Limitações e pendências:** validação física em iPhone/Safari e Android (gestos de zoom, salvar na galeria/Fotos, gravação M4A, Web Push, emblema e cartão central) pendente; criptografia ponta a ponta ainda não implementada.

## [1.0.6] - 2026-12-08

- Contador de mensagens não lidas no ícone do PWA, atualizado em segundo plano durante o Web Push e sincronizado com a API durante o uso.
- Notificações do sistema identificadas por mensagem, com alerta de resposta solicitada e abertura do aplicativo ao tocar; notificações lidas removidas no PWA quando suportado.
- Mantido o cartão central com respostas rápidas para solicitações de resposta dentro do aplicativo, com diagnóstico de permissão e suporte ao contador.
- Validação: 17 testes Python, 5 cenários simulados de Service Worker, 36 verificações Java, compilação e lint de release; APK assinado, backup verificado e arquivos publicados conferidos via HTTPS.
- Pendente: validação real de push, emblema e cartão central em iPhone físico. O iOS não permite sobrepor o cartão personalizado a outros aplicativos.

## [1.0.5] - 2026-12-08

- Interface PWA alinhada ao Android, com cartão central, respostas rápidas, lembretes, busca, gravação de áudio M4A em navegadores compatíveis e fila de envio offline criptografada.
- Web Push para PWA instalado, mediante autorização no iOS 16.4 ou superior.
- Validação: 16 testes Python, 36 verificações Java, compilação e lint de release, fluxos do PWA em Chromium com banco isolado, backup e publicação HTTPS.
- Pendente: validação em iPhone físico e histórico offline completo.

## [1.0.4] - 2026-12-08

- Adicionada a opção **Sobre** para todos os perfis no Android, com logomarca, versão instalada e data de lançamento, inclusive sem internet.
- Restabelecidas as restrições de segurança e recursos do contêiner.
- Validação: 15 testes Python, 36 verificações Java, compilação e lint de release; APK assinado, backup e download HTTPS verificados.
- Pendente: teste visual da nova tela em Android.

## [1.0.3] - 2026-12-08

- Adicionado aplicativo web instalável (PWA) para iPhone e iPad, usando as mesmas contas e conversas do Android.
- Incluídos manifesto, ícones, instruções de instalação e proteção de sessão web.
- Validação: 15 testes Python, 36 verificações Java, sintaxe JavaScript, compilação e lint de release; arquivos web e APK verificados via HTTPS.
- Pendentes: teste em iPhone físico, notificações push em segundo plano, gravação de voz integrada e fila offline persistente no PWA.

## [1.0.2] - 2026-12-08

- Busca integrada ao chat com destaque do termo, contador e setas de navegação entre ocorrências, incluindo mensagens antigas.
- Validação: 14 testes Python, 36 verificações Java, compilação e lint de release; APK, backup e publicação verificados.
- Pendente: teste visual da barra de busca em Android.

## [1.0.1] - 2026-12-08

- Resultados da busca passaram a abrir a mensagem correspondente com destaque e histórico ao redor, mesmo fora das 100 mensagens recentes.
- A atualização periódica preserva a posição durante a consulta, e o retorno ao histórico recente é explícito.
- Validação: 14 testes Python, 36 verificações Java, compilação e lint de release; APK, backup e publicação verificados.
- Pendente: teste visual do fluxo de busca em Android.

## [1.0.0] - 2026-12-08

- Reforçado o isolamento de notificações, consultas e mídias entre sessões e o encerramento após revogação.
- Corrigidas duplicações de envio, compatibilidade com teclado e ações de toque.
- Adicionadas informações verificáveis de distribuição e backup externo criptografado.
- Validação: 13 testes Python, 36 verificações Java, compilação e lint de release; fluxos principais em emulador, backup e download HTTPS verificados.
- Pendentes: teste físico, TalkBack, auditoria independente e validação completa da interface de recuperação.
