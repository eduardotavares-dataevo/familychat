# Regras permanentes do FamilyChat

- O responsável autorizou expressamente publicar na VPS a cada alteração funcional, visual ou correção. Não aguardar um novo pedido de publicação.
- A entrega só é considerada concluída após testes, compilação release, assinatura com a chave existente, publicação do backend e APK e validação externa via HTTPS.
- Usar somente o serviço FamilyChat, preservando o volume familychat_data, contas, convites e mensagens. Criar e verificar backup SQLite antes de trocar o contêiner; manter a versão anterior para reversão. Não alterar outros sistemas nem o proxy compartilhado sem necessidade.
- Confirmar versão efetivamente servida, saúde do contêiner e SHA-256 do APK disponível em https://familychat.dataevo.com.br/download/familychat.apk.
- Se alguma operação for bloqueada ou falhar, informar explicitamente a etapa e a versão que permanece publicada; não declarar conclusão sem evidência.
- A cada nova versão (melhoria, funcionalidade ou correção), registrar em português um resumo do que mudou no `CHANGELOG.md`, com versão, data, novidades, correções, testes realizados e limitações relevantes. Atualizar também o histórico técnico em `docs/OPERACAO.md` e a versão indicada no README.
- Após validar a publicação na VPS, criar um commit da versão com resumo das alterações, enviá-lo ao GitHub e publicar a tag `vX.Y.Z` apontando para o commit exato da versão (nunca para código de outra versão). Conferir no GitHub se o commit, a tag e o `CHANGELOG.md` estão disponíveis antes de declarar a entrega concluída. Quando houver acesso à criação de GitHub Releases, publicar também as mesmas notas na seção Releases. Não incluir credenciais, dados familiares ou informações privadas nas notas.
