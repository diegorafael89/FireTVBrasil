# TV Brasil para Fire TV
1. Crie um repositório no GitHub e envie estes arquivos (git push).
2. Aba Actions > "Build APK" > aguarde ~3 min > baixe o artefato TVBrasil-apk (app-debug.apk).
3. Fire TV: Configurações > Minha Fire TV > Opções do desenvolvedor > Instalar apps desconhecidos / Depuração ADB.
4. Instale pelo app Downloader ou por ADB:
   adb connect IP_DO_FIRESTICK:5555 && adb install app-debug.apk
Uso: OK/Menu/Esquerda abre a lista; Voltar alterna entre lista e vídeo.

v1.1: o app abre direto na CNN Brasil e mantém o canal sempre ativo (sem pausa, com reconexão automática). Voltar apenas abre/fecha a lista; use Home para sair.
Com a lista fechada: seta para cima = próximo canal, seta para baixo = canal anterior.
Ordem fixa da lista: 1º CNN Brasil, 2º GloboNews, depois os demais canais ativos.

v1.2: lista de canais atualizada automaticamente a cada 6h (sem interromper o canal). Fontes: iptv-org (principal) + brito219/iptv-brasil (extra). CNN Brasil é o canal principal, com 2 fontes (1080p e 720p) que se revezam se uma cair.

v1.3: escolha do canal principal. Com a lista aberta, segure OK (ou aperte Menu) num canal para defini-lo como principal (★). Ele fica salvo e é o canal em que o app abre. Para voltar ao padrão, defina a CNN Brasil novamente.
