# Rinha de Backend 2026 — Fraud Detection API

## Stack
Java 25, GraalVM Native Image, Spring Boot WebFlux, IVF KNN, Panama Vector API, nginx

## Specs
Toda a implementação é guiada pelos arquivos em `spec/`:
- @spec/IMPLEMENTATION-GUIDE.md — roadmap com critérios de aceite por step
- @spec/SPEC-00-OVERVIEW.md — visão geral e decisões de arquitetura
- @spec/SPEC-01-MEMORY-BUDGET.md — layout de memória e quantização int8
- @spec/SPEC-02-DATA-PIPELINE.md — carregamento do dataset
- @spec/SPEC-03-VECTORIZER.md — conversão transação → float[14]
- @spec/SPEC-04-IVF-INDEX.md — índice IVF + Panama Vector API
- @spec/SPEC-05-API.md — endpoints REST
- @spec/SPEC-06-STARTUP.md — sequência de startup e readiness gate
- @spec/SPEC-07-GRAALVM-NATIVE.md — configuração do Native Image
- @spec/SPEC-08-DEPLOYMENT.md — Dockerfile, docker-compose, nginx

## Regra de implementação
Implemente APENAS o step solicitado. Não avance para o próximo step sem confirmação.
Verifique os critérios de aceite definidos no IMPLEMENTATION-GUIDE.md antes de encerrar.