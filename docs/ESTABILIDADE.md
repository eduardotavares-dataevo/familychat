# FamilyChat — preparação da versão estável

## Estado da 0.15.0

A versão 0.15.0 incorpora a experiência de uso da 0.14 e as medidas de segurança e manutenção da 0.15. A publicação utiliza o volume SQLite original e o APK assinado com o certificado já utilizado. O CI executa integração Python, verificações Java, build release e lint, sem acesso à chave privada de assinatura. O APK oficial é distribuído por HTTPS no site do FamilyChat.

## Revisão de segurança

| Controle | Situação |
| --- | --- |
| Autenticação | Convite individual, scrypt com sal, limitação de tentativas e tokens aleatórios armazenados como hash no servidor. |
| Sessões | Expiração absoluta de 30 dias, até 10 sessões por conta, revogação das demais e invalidação após recuperação. |
| Recuperação | Código aleatório de uso único, expiração de uma hora, hash no banco e limitação de tentativas. Apenas administrador para membros ativos; operador para o administrador. |
| Autorização | Busca, histórico e mídia limitados à participação; testes verificam isolamento de terceiros e de novos integrantes em mensagens antigas do grupo. |
| Android | HTTPS obrigatório, token e fila protegidos pelo Keystore, backups e transferências do sistema desabilitados, serviço não exportado. |
| VPS | Contêiner sem privilégios, raiz somente leitura, recursos limitados, volume persistente e backup restaurado em cópia isolada. |
| Riscos remanescentes | Operador da VPS pode ler conteúdo; backup contém dados em claro e está no mesmo host; limitação de tentativas em memória perde estado ao reiniciar; notificações e arquivos temporários exigem verificação em aparelho. |

## Planejamento de criptografia ponta a ponta (E2EE)

Não implementar um protocolo criptográfico próprio. Avaliar biblioteca auditada e mantida com protocolo Signal para sessões individuais e abordagem padronizada para grupos, incluindo MLS (RFC 9420) quando adequado. Validar licença, suporte Android/Java, interoperabilidade e manutenção antes da escolha.

1. Definir modelo de ameaça: servidor, operador, invasor com cópia do banco, dispositivos comprometidos, metadados e perda de dispositivo. O objetivo é proteger conteúdo do servidor; metadados e aparelhos comprometidos exigem controles próprios.
2. Criar identidade e chaves por dispositivo, proteger chaves privadas com Keystore e publicar somente as chaves públicas. Verificar identidades com código de segurança ou QR, com alerta de mudança de identidade.
3. Implementar estabelecimento de sessões, rotação de chaves, autenticação de mensagens, proteção contra repetição, sigilo futuro e recuperação após comprometimento segundo o protocolo selecionado.
4. Criptografar texto e mídias antes de enviar; limitar o servidor a envelopes opacos. Decidir notificações sem conteúdo, busca local, múltiplos aparelhos, convites, saída de membro e rotação de chaves de grupo.
5. Planejar migração explícita: históricos antigos em claro não ganham proteção retroativa; preservar compatibilidade enquanto a família atualiza, sem rebaixamento silencioso para mensagens em claro.
6. Definir recuperação sem custódia de chaves pelo servidor; recuperação de conta não implica recuperação automática do histórico criptografado. Planejar backup local criptografado e código de recuperação sob controle do usuário.
7. Exigir revisão criptográfica independente, testes de interoperabilidade e migração antes de declarar E2EE disponível.

## Critérios para liberar 1.0

- [x] Integração Python: 10 testes, incluindo isolamento, busca, recuperação, revogação e backup.
- [x] Verificações Java: 36 asserções.
- [x] Build Android release e lint sem erros, APK assinado com certificado original.
- [x] Deploy com backup prévio e reversão, validação HTTPS e hash público.
- [x] Melhorias iniciais de acessibilidade: ações com área de toque de 48 dp, descrições de ícones, separação por data e suporte ao gesto de voltar.
- [ ] Validar CI executada no GitHub.
- [ ] Revisão de segurança independente e tratamento dos achados relevantes.
- [ ] Emulador Android: cadastro, entrada, busca, prévias, reprodução, atualização, recuperação e revogação.
- [ ] Aparelhos reais: envio offline e reconexão, notificações, áudio, imagem, diferentes tamanhos de tela e TalkBack.
- [ ] Backup externo criptografado com recuperação de desastre em ambiente isolado.
- [ ] Publicar a versão 1.0 apenas após os critérios essenciais acima.

Chamadas de voz ou vídeo ficam para uma etapa posterior. E2EE é um projeto próprio; não anunciar o recurso antes de concluí-lo e auditá-lo.
