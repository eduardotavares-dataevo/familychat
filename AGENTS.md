# Regras permanentes do FamilyChat

- O responsável autorizou expressamente publicar na VPS a cada alteração funcional, visual ou correção. Não aguardar um novo pedido de publicação.
- A entrega só é considerada concluída após testes, compilação release, assinatura com a chave existente, publicação do backend e APK e validação externa via HTTPS.
- Usar somente o serviço FamilyChat, preservando o volume familychat_data, contas, convites e mensagens. Criar e verificar backup SQLite antes de trocar o contêiner; manter a versão anterior para reversão. Não alterar outros sistemas nem o proxy compartilhado sem necessidade.
- Confirmar versão efetivamente servida, saúde do contêiner e SHA-256 do APK disponível em https://familychat.dataevo.com.br/download/familychat.apk.
- Se alguma operação for bloqueada ou falhar, informar explicitamente a etapa e a versão que permanece publicada; não declarar conclusão sem evidência.
