#!/usr/bin/env bash
# Rebuild only the C source tables used by the pinned speech build.
set -eu
cd "$(dirname "$0")"
compiler=$(mktemp)
trap 'rm -f "$compiler"' EXIT
cc -std=c99 generate_codebook.c -lm -o "$compiler"
"$compiler" lsp_cb codebook/lsp{1..10}.txt > generated/codebook.c
"$compiler" lsp_cbd codebook/dlsp{1..10}.txt > generated/codebookd.c
"$compiler" lsp_cbjmv codebook/lspjmv{1..3}.txt > generated/codebookjmv.c
"$compiler" ge_cb codebook/gecb.txt > generated/codebookge.c
"$compiler" newamp1vq_cb codebook/train_120_{1,2}.txt > generated/codebooknewamp1.c
"$compiler" newamp1_energy_cb codebook/newamp1_energy_q.txt > generated/codebooknewamp1_energy.c
