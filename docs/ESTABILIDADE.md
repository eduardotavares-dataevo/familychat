# FamilyChat — preparação da versão estável

## Estado da 1.0.0

A versão 1.0.0 incorpora a experiência de uso da 0.14, as medidas de segurança e manutenção da 0.15 e a revisão de sessões, acessibilidade inicial e distribuição. A publicação utiliza o volume SQLite original e o APK assinado com o certificado já utilizado. O CI executa integração Python, verificações Java, build release e lint, sem acesso à chave privada de assinatura. O APK oficial é distribuído por HTTPS no site do FamilyChat. A versão 1.0 foi liberada para uso familiar após os testes locais, emulador e verificação da VPS; a validação em dispositivos físicos e a auditoria independente são complementos ainda pendentes.

## Revisão de segurança

| Controle | Situação |
| --- | --- |
| Autenticação | Convite individual, scrypt com sal, limitação de tentativas e tokens aleatórios armazenados como hash no servidor. |
| Sessões | Expiração absoluta de 30 dias, até 10 sessões por conta, revogação das demais e invalidação após recuperação. |
| Recuperação | Código aleatório de uso único, expiração de uma hora, hash no banco e limitação de tentativas. Apenas administrador para membros ativos; operador para o administrador. |
| Autorização | Busca, histórico e mídia limitados à participação; testes verificam isolamento de terceiros e de novos integrantes em mensagens antigas do grupo. |
| Android | HTTPS obrigatório, token e fila protegidos pelo Keystore, backups e transferências do sistema desabilitados, serviço não exportado. |
| VPS | Contêiner sem privilégios, raiz somente leitura, recursos limitados, volume persistente e backup restaurado em cópia isolada. |
| Cópia externa | Backup age no Mac, transferência SSH, teste de restauração em memória, retenção de 30 cópias; depende da disponibilidade da sessão do Mac. |
| Riscos remanescentes | Operador da VPS pode ler conteúdo; backup local da VPS contém dados em claro; limitação de tentativas em memória perde estado ao reiniciar; notificações e arquivos temporários exigem verificação em aparelho físico. |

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

- [x] Integração Python: 13 testes, incluindo isolamento, busca, recuperação, revogação, backup, integridade do APK e repetição de envio.
- [x] Verificações Java: 36 asserções.
- [x] Build Android release e lint sem erros, APK assinado com certificado original.
- [x] Deploy com backup prévio e reversão, validação HTTPS e hash público.
- [x] Melhorias iniciais de acessibilidade: ações com área de toque de 48 dp, descrições de ícones, separação por data e suporte ao gesto de voltar.
- [x] CI anterior (0.15) executada com sucesso no GitHub; reexecutar para cada mudança.
- [ ] Revisão de segurança independente e tratamento dos achados relevantes.
- [x] Revisão de segurança do código: vinculação de notificações, cursores e mídia à sessão, revogação, proteção de diálogos e idempotência.
- [x] Emulador Android 36: cadastro, entrada preservada após atualização, texto, busca, prévias e envio de áudio/imagem, fila offline após reinício e reconexão, revogação e verificação da versão.
- [ ] Emulador: recuperação completa pela interface (API testada; diálogo aberto, automação de entrada bloqueada).
- [ ] Aparelhos reais: envio offline e reconexão, notificações, áudio, imagem, diferentes tamanhos de tela e TalkBack.
- [x] Backup externo criptografado com recuperação em memória isolada e rotina diária no Mac.
- [x] Publicar a versão 1.0, com as validações complementares pendentes documentadas.

Chamadas de voz ou vídeo ficam para uma etapa posterior. E2EE é um projeto próprio; não anunciar o recurso antes de concluí-lo e auditá-lo.
