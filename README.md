# OSRS Translate PT-BR Testing

Versao publica de testes do plugin RuneLite **OSRS Translate PT-BR**.

Este repositorio existe para permitir que outras pessoas testem a traducao antes de uma versao oficial no Plugin Hub.

## Pre-requisitos

- Git
- JDK 11, de preferencia Eclipse Temurin/Adoptium

## Como testar

```powershell
git clone https://github.com/walterrezende12-tech/osrs-translate-ptbr-testing.git
cd osrs-translate-ptbr-testing
.\gradlew.bat build
.\gradlew.bat run
```

No RuneLite aberto pelo Gradle, ative o plugin **OSRS Translate PT-BR Testing**.

## O que traduz

- Dialogos de NPCs e jogador
- Opcoes de dialogo
- Mensagens do chat
- Opcoes de menu
- Falas acima da cabeca
- Skill Guide
- Quest Journal
- Livros, notas e algumas interfaces de item
- Tela de boas-vindas e configuracoes suportadas

## Observacoes

- Esta e uma versao de testes.
- Algumas traducoes podem estar incompletas ou precisar de revisao.
- Para atualizar mudancas locais, feche o RuneLite e rode novamente `.\gradlew.bat run`.
