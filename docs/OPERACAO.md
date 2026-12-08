# FamilyChat — documentação técnica e histórico de versões

[Voltar ao guia de uso](../README.md).

Protótipo Android nativo (Java, sem dependências externas de interface) e API privada Python/SQLite. Android 8 ou superior. Cadastro por e-mail, senha e convite individual; conversas de texto privadas e grupo familiar; confirmação de entrega, leitura e resposta associada à mensagem.

## Estado
- APK de desenvolvimento: `app/build/outputs/apk/debug/app-debug.apk` (não distribuir como versão final).
- A conexão em segundo plano é voluntária e mantém uma notificação de serviço visível. Usa long polling HTTPS, não FCM. O sistema pode interromper o serviço; abrir o aplicativo restabelece a conexão se habilitada.
- O alerta central é opcional, dispensável pelo X, aparece por até 60 segundos em aparelhos desbloqueados com tela ativa, depende da permissão de sobreposição e não bloqueia o tablet. Fechar ou atingir o tempo limite adia o lembrete por um minuto, em vez de descartar definitivamente. Quando o usuário sai do aplicativo sem responder, uma solicitação pendente das últimas 24 horas pode reaparecer, se a conexão e os lembretes estiverem ativos. Há até duas reexibições por solicitação, e os descartes definitivos registrados nas versões anteriores são respeitados. Desde a versão 0.12.0, o envio confirmado pelo servidor com vínculo explícito ao pedido resolve somente aquele pedido para o destinatário; ler, abrir ou enviar mensagem sem vínculo não resolve. Os registros anteriores são preservados. Desde a versão 0.11.0, o interruptor de lembretes no aplicativo é exclusivo do administrador para a própria conta; os demais membros mantêm acesso aos controles de conexão e permissões do Android. As notificações comuns seguem as regras do Android. Não há garantia de entrega em tempo real durante Doze, falta de rede ou encerramento pelo sistema.
- A versão 0.3.0 adiciona compositor ajustado aos insets do teclado, interface de conversa, imagens JPEG comprimidas e gravação AAC/M4A (até 2 minutos). Limite de 1 MiB por arquivo e 128 MiB de mídia por instância. Download exige sessão e participação na conversa. Mídia é armazenada no SQLite, arquivos temporários de áudio são privados. Não inclui chamadas, lembretes periódicos, verificação automática de e-mail, criptografia ponta a ponta nem testes em tablet físico. O operador do servidor pode ler mensagens e mídias. Acesso limitado por convite e HTTPS obrigatório no cliente.
- Nenhuma conta é criada automaticamente; o responsável distribui códigos de convite por um canal privado. O código é associado ao e-mail e expira em 72h.
- O painel **Gerenciar família** é exclusivo do administrador. Permite gerar, renovar, cancelar e compartilhar convites pelo seletor Android (inclusive WhatsApp) ou aplicativo de e-mail, copiar o convite e bloquear/reativar membros. O envio é confirmado pelo usuário no aplicativo escolhido; não há envio SMTP automático. Convites renovados invalidam o código anterior.

## Compilação local
JDK 21, Gradle 9.4.1, Android SDK 36 e Python 3.10+ com OpenSSL e hashlib.scrypt.
`gradle :app:assembleDebug`
`cd server && python3 -m unittest -v test_server.py`

## Publicação
Versão 0.13.0: publicada na VPS em 08/12/2026. Fila persistente de texto e mídia criptografada com AES-GCM e chave Android Keystore, snapshots locais de conversas e histórico, tentativas com backoff e identificador de envio estável, indicação de pendência/recusa e diagnóstico local de permissões. Sete testes de integração e 28 verificações Java aprovados, compilação release e assinatura concluídas (726 KB). HTTPS, saúde e SHA-256 conferidos; backup íntegro e contêiner familychat-rollback-0120 preservados. Teste de persistência e recuperação de rede no Android pendente por falta de dispositivo conectado. FCM ainda não integrado: não há configuração de projeto Firebase para o pacote br.com.dataevo.familychat. Long polling permanece ativo.
Versão 0.12.0: publicada na VPS em 08/12/2026. Respostas rápidas no cartão e na notificação, central de pedidos enviados/recebidos com status individual, confirmação por mensagem vinculada e prévia da mensagem citada. Sete testes de integração e 14 verificações Java aprovados; compilação release e assinatura concluídas (722 KB). HTTPS, saúde e SHA-256 do APK conferidos; backup íntegro e contêiner familychat-rollback-0110 preservados. Validação visual e teste de notificações em aparelhos reais pendentes.
Versão 0.11.0: publicada e validada na VPS em 07/12/2026. Opção de ativar/desativar lembretes exibida somente para o administrador, com preferência por conta; demais membros recebem lembretes conforme as permissões do Android, com intervalo de um minuto, até duas repetições e possibilidade de dispensar o cartão. Seis testes de integração e 14 verificações Java aprovados. APK assinado de 714 KB, instalado no emulador. HTTPS, saúde do contêiner e SHA-256 conferidos; backup íntegro e contêiner anterior familychat-rollback-0100 preservados. Validação visual do menu em ambas as contas e teste ponta a ponta em aparelho físico pendentes.
Versão 0.10.0: publicada na VPS em 07/12/2026. Intervalo de adiamento reduzido de cinco minutos para um minuto; limite de duas reexibições e controles locais mantidos. Seis testes de integração e dez verificações Java aprovados. APK assinado de 714 KB instalado no emulador. HTTPS, saúde e SHA-256 conferidos; backup íntegro e contêiner familychat-rollback-090 preservados. Teste ponta a ponta do intervalo real em dispositivo físico pendente.
Versão 0.9.0: publicada na VPS em 07/12/2026. Corrigido o descarte definitivo pelo X para adiar novas solicitações por cinco minutos, com até dois lembretes adicionais, controle de opt-out local e verificação de pendência no servidor. Seis testes de integração e dez verificações da política Java aprovados. APK assinado de 714 KB, instalado no emulador. HTTPS, saúde e SHA-256 conferidos; backup íntegro e contêiner familychat-rollback-080 preservados. Teste ponta a ponta do intervalo de cinco minutos em aparelho real pendente.
Versão 0.8.0: publicada na VPS em 07/12/2026. Tema escuro nativo, cartão central escuro com ação Responder e X para dispensar; consulta autenticada de solicitações pendentes e lembrete ao sair sem enviar mensagem, com controle local em Configurações. Seis testes aprovados, incluindo resolução de pendências e isolamento de conversas. APK assinado de 714 KB, instalado no emulador; saúde, HTTPS e SHA-256 do download conferidos. Backup íntegro e contêiner anterior familychat-rollback-070 preservados. Falta validar a sequência completa de alerta, saída e resposta em dispositivos reais.
Versão 0.7.0: publicada e validada em 07/12/2026. Removida a navegação inferior e as configurações dentro do chat. Menu de três pontos na lista concentra Configurações e Gerenciar família (somente administrador). Notificações usam símbolo monocromático da família na barra de status e logomarca colorida no cartão. Cinco testes de integração aprovados, APK assinado de 710 KB, contêiner saudável, HTTPS e SHA-256 verificados. Backup íntegro, volume original e contêiner familychat-rollback-060 preservados. Emulador atualizado; lista sem botões inferiores e abertura do menu verificadas. Conferência visual de nova notificação recebida ainda pendente.
Versão 0.6.0: publicada na VPS em 07/12/2026. Notificação central redesenhada com logomarca, mensagem destacada, ações verde e verde-claro, layout responsivo. Cinco testes de integração aprovados, APK release assinado (710 KB), instalado no emulador. HTTPS, saúde do contêiner e SHA-256 do APK público validados. Backup íntegro antes da atualização e volume original preservado; contêiner anterior mantido como familychat-rollback-050. Teste visual da notificação recebida em tempo real ainda pendente.
Regra permanente: publicar e validar na VPS cada atualização funcional, sem depender de novo pedido do responsável. Ver [AGENTS.md](../AGENTS.md).
Versão 0.5.0: publicada em 07/12/2026, incluindo lista de conversas, solicitação automática de resposta e logomarca fornecida pelo responsável, com ícone adaptativo Android. Cinco testes aprovados; APK assinado de 710 KB instalado no emulador. Contêiner saudável e SHA-256 do APK servido conferido via HTTPS. Volume original preservado, backup SQLite íntegro e contêiner anterior `familychat-rollback-030` mantido para reversão. A versão 0.4.0 foi incorporada à 0.5.0.
Versão 0.3.0: publicada em 07/12/2026. Contêiner `familychat` atualizado para `familychat:0.3.0`, mantendo o volume existente. Saúde, página HTTPS e SHA-256 do APK publicado foram verificados. Backup SQLite íntegro criado antes da atualização; contêiner anterior preservado, parado, como `familychat-rollback-020`. Teste ponta a ponta de mídia e teclado em dispositivo físico ainda pendente.
Em 07/12/2026, a versão 0.2.0 foi publicada na VPS em `https://familychat.dataevo.com.br/`. O APK de distribuição está disponível em `https://familychat.dataevo.com.br/download/familychat.apk`. A API roda no contêiner `familychat`, imagem `familychat:0.2.0`, rede `omni_internal` e volume persistente `familychat_data`, como UID 10001, sem portas publicadas diretamente. O proxy Caddy compartilhado oferece HTTPS e encaminha para `familychat:7861`. A saúde e o SHA-256 do APK publicado foram verificados. Configurar uma rotina de backup protegido do volume antes de utilizar dados reais. A chave de assinatura local deve ser preservada para as próximas versões.
O servidor escuta em 127.0.0.1:7861 por padrão; no contêiner escuta na interface interna.
Não usar HTTP público nem executar com privilégios de root. Exemplo Caddy:

```
familychat.dataevo.com.br {
    reverse_proxy 127.0.0.1:7861
}
```

Para inicializar e operar no diretório da API, como usuário do serviço:

```sh
python3 server.py init
python3 server.py invite-admin responsavel@example.com
python3 server.py serve
```

Para invalidar sessões de uma conta: `python3 server.py revoke pessoa@example.com` (a conta ainda pode entrar com sua senha). O cadastro é fechado por padrão; não divulgar convites nem credenciais nos logs. Nunca colocar banco de dados ou chaves no repositório.

Substitua o e-mail de exemplo pelo e-mail do responsável, usando o mesmo banco do serviço. O convite de administrador deve ser entregue privadamente ao responsável. Se a conta já existir, use `python3 server.py promote-admin responsavel@example.com` uma única vez. Depois de entrar no aplicativo, o responsável poderá convidar os demais membros sem acessar o terminal. Não promova usuários automaticamente.

Em uma instalação nova na VPS, o convite inicial pode ser gerado com `docker exec familychat python /app/server.py invite-admin responsavel@example.com`. Não execute novamente para uma família já configurada.
