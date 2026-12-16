package sol_rdp.rpc;

import sol_rdp.cpn.Arco;
import sol_rdp.cpn.Lugar;
import sol_rdp.cpn.Transicao;
import sol_rdp.solidity.*;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class RPCBuilder {

    private List<Lugar> lugares;
    private List<Transicao> transicoes;
    private List<Arco> arcos;
    private Map<String, Lugar> lugaresVariaveis;
    private Map<String, Transicao> transicoesFunc;
    private int idCounter;
    private Map<String, GerenciadorVariaveis> gerenciadoresLocais;

    // Metadados das variáveis indexadas para o lugar consolidado chaves_init
    private List<VariavelGlobal> variaveisIndexadas;
    private Map<String, Integer> indiceVariavelNaTupla; // nomeVar -> i (0..k-1)
    private Map<String, String> variavelListaPorVar; // nomeVar -> "L1", "L2", ...
    private Map<String, String> tipoListaPorVar; // nomeVar -> "ADDRESS_LIST", "UINT_LIST", "PAIR_UINT_UINT_LIST"
    private Lugar lugarChavesInit;

    // Metadados de acessos 2D (ex.: pedidosParaCozinha[uint8(c)][uint8(p)]) para subrede init sob demanda
    private List<Acesso2D> acessos2D;

    // Conjunto de variáveis de estado modeladas como lista dinâmica (ex.: Comanda[] com push/pop)
    private Set<String> arraysDinamicosLista;

    private static class Acesso2D {
        final String nomeVar;
        final String idTransicao;
        final String exprIdx1SML;
        final String exprIdx2SML;
        final Set<String> varsUsadas;
        final Map<String, String> tiposVars;

        Acesso2D(String nomeVar, String idTransicao, String exprIdx1SML, String exprIdx2SML,
                Set<String> varsUsadas, Map<String, String> tiposVars) {
            this.nomeVar = nomeVar;
            this.idTransicao = idTransicao;
            this.exprIdx1SML = exprIdx1SML;
            this.exprIdx2SML = exprIdx2SML;
            this.varsUsadas = varsUsadas;
            this.tiposVars = tiposVars;
        }
    }

    public RPCBuilder() {
        this.lugares = new ArrayList<>();
        this.transicoes = new ArrayList<>();
        this.arcos = new ArrayList<>();
        this.lugaresVariaveis = new LinkedHashMap<>();
        this.transicoesFunc = new LinkedHashMap<>();
        this.idCounter = 0;
        this.gerenciadoresLocais = new LinkedHashMap<>();
        this.variaveisIndexadas = new ArrayList<>();
        this.indiceVariavelNaTupla = new LinkedHashMap<>();
        this.variavelListaPorVar = new LinkedHashMap<>();
        this.tipoListaPorVar = new LinkedHashMap<>();
        this.acessos2D = new ArrayList<>();
        this.arraysDinamicosLista = new LinkedHashSet<>();
    }

    private String proximoId(String prefixo) {
        return prefixo + (++idCounter);
    }

    private boolean ehVariavelEspecialMsg(String nomeVar) {
        if (nomeVar == null)
            return false;
        String n = nomeVar.trim();
        return n.equalsIgnoreCase("msg.sender")
                || n.equalsIgnoreCase("msg.send")
                || n.equalsIgnoreCase("msg.value");
    }

    private boolean ehFuncaoConstrutora(FuncaoSolidity func) {
        if (func == null)
            return false;
        return func.isConstructor()
                || func.getNome().equalsIgnoreCase("constructor")
                || func.getNome().equalsIgnoreCase("construtor");
    }

    private boolean ehFuncaoSomenteLeitura(FuncaoSolidity func) {
        if (func == null || ehFuncaoConstrutora(func)) {
            return false;
        }
        List<String> mods = func.getModifiers();
        if (mods == null) {
            return false;
        }
        for (String m : mods) {
            if ("view".equalsIgnoreCase(m) || "pure".equalsIgnoreCase(m)) {
                return true;
            }
        }
        return false;
    }

    private boolean ehArrayDinamicoLista(VariavelGlobal var) {
        return var != null && this.arraysDinamicosLista.contains(var.getNome());
    }

    public void construirRPC(ListasInfo info) {
        normalizarVariaveisGlobais(info);
        detectarArraysDinamicosLista(info);
        garantirExistenciaConstrutor(info);
        criarLugaresVariaveis(info);
        criarLugaresOraculos(info);
        criarTransicoesFuncoes(info);
        criarArcosFluxoDados(info);
        criarArcosDeChamadas(info);
        criarSubredeInicializacaoSobDemanda(info);
    }

    private void detectarArraysDinamicosLista(ListasInfo info) {
        for (VariavelGlobal var : info.getVariaveisGlobais()) {
            if (!var.isArrayDinamico()) {
                continue;
            }
            for (OperacaoSolidity op : info.getOperacoes()) {
                if (op.getVariavelDestino().equals(var.getNome())
                        && ("PUSH".equals(op.getOperador()) || "POP".equals(op.getOperador()))) {
                    this.arraysDinamicosLista.add(var.getNome());
                    break;
                }
            }
        }
    }

    private void normalizarVariaveisGlobais(ListasInfo info) {
        for (VariavelGlobal var : info.getVariaveisGlobais()) {
            if (ehVariavelEspecialMsg(var.getNome()))
                continue;

            String tipo = (var.getTipo() != null) ? var.getTipo().trim() : "";
            String nome = (var.getNome() != null) ? var.getNome().trim() : "";
            String tipoIndice = (var.getTipoIndice() != null) ? var.getTipoIndice().trim() : "";

            if (tipo.contains("[")) {
                if (tipo.endsWith("[]")) {
                    var.setArrayDinamico(true);
                }
                String tipoBase = tipo.substring(0, tipo.indexOf('[')).trim();
                var.setTipo(tipoBase);
                if (tipoIndice.isEmpty()) {
                    var.setTipoIndice("uint");
                }
            }

            if (nome.contains("[")) {
                String nomeBase = nome.substring(0, nome.indexOf('[')).trim();
                var.setNome(nomeBase);
                if (var.getTipoIndice() == null || var.getTipoIndice().trim().isEmpty()) {
                    var.setTipoIndice("uint");
                }
            }

            if (var.getTipoIndice() == null || var.getTipoIndice().trim().isEmpty()) {
                if (variavelAcessadaComColchetesNoContrato(var.getNome(), info)) {
                    var.setTipoIndice("uint");
                }
            }
        }
    }

    private boolean variavelAcessadaComColchetesNoContrato(String nomeVar, ListasInfo info) {
        String padrao = nomeVar + "[";
        for (OperacaoSolidity op : info.getOperacoes()) {
            if (op.getVariavelDestino().contains(padrao))
                return true;
            for (String oper : op.getOperandos()) {
                if (oper.contains(padrao))
                    return true;
            }
        }
        for (Condicional cond : info.getCondicionais()) {
            if (cond.getExpressao().contains(padrao))
                return true;
        }
        return false;
    }

    private void garantirExistenciaConstrutor(ListasInfo info) {
        boolean temConstrutor = false;
        for (FuncaoSolidity f : info.getFuncoes()) {
            if (ehFuncaoConstrutora(f)) {
                temConstrutor = true;
                break;
            }
        }

        if (!temConstrutor) {
            FuncaoSolidity construtorPadrao = new FuncaoSolidity(
                    "construtor",
                    new ArrayList<>(),
                    new ArrayList<>(),
                    "public",
                    new LinkedHashMap<>(),
                    0,
                    1,
                    new ArrayList<>(),
                    true);
            info.adicionarFuncao(construtorPadrao);
        }
    }

    public void criarLugaresVariaveis(ListasInfo info) {
        int idxLista = 1;
        for (VariavelGlobal var : info.getVariaveisGlobais()) {
            if (ehVariavelEspecialMsg(var.getNome())) {
                continue;
            }

            String colorSet = obterColorSetVariavel(var);
            Lugar lugar = new Lugar(proximoId("P"), var.getNome(), colorSet, "", false);
            this.lugares.add(lugar);
            this.lugaresVariaveis.put(var.getNome(), lugar);

            if (ehVariavelIndexada(var) && !ehArrayDinamicoLista(var)) {
                int pos = variaveisIndexadas.size();
                variaveisIndexadas.add(var);
                indiceVariavelNaTupla.put(var.getNome(), pos);

                String varLista = "L" + idxLista++;
                String tipoListaSML;
                if (var.isMapeamento2D()) {
                    String t1 = mapearTipoPrimitivoSML(var.getTipoIndice());
                    String t2 = mapearTipoPrimitivoSML(var.getTipoIndice2());
                    tipoListaSML = "PAIR_" + t1 + "_" + t2 + "_LIST";
                } else {
                    String tipoIndiceSML = mapearTipoPrimitivoSML(var.getTipoIndice());
                    tipoListaSML = tipoIndiceSML + "_LIST";
                }

                variavelListaPorVar.put(var.getNome(), varLista);
                tipoListaPorVar.put(var.getNome(), tipoListaSML);
            }
        }

        if (!variaveisIndexadas.isEmpty()) {
            String colorSetChavesInit;
            if (variaveisIndexadas.size() == 1) {
                colorSetChavesInit = tipoListaPorVar.get(variaveisIndexadas.get(0).getNome());
            } else {
                colorSetChavesInit = String.join("x", tipoListaPorVar.values());
            }
            this.lugarChavesInit = new Lugar(proximoId("P"), "chaves_init", colorSetChavesInit, "", false);
            this.lugares.add(this.lugarChavesInit);
            this.lugaresVariaveis.put("chaves_init", this.lugarChavesInit);
        }
    }

    public void criarLugaresOraculos(ListasInfo info) {
        boolean usaMsgSender = false;
        boolean usaMsgValue = false;

        Set<String> funcoesAtivas = new HashSet<>();
        for (FuncaoSolidity f : info.getFuncoes()) {
            if (!ehFuncaoSomenteLeitura(f)) {
                funcoesAtivas.add(f.getNome());
            }
        }

        for (OperacaoSolidity op : info.getOperacoes()) {
            if (!funcoesAtivas.contains(op.getNomeFuncao())) continue;
            String textoOp = op.getVariavelDestino() + " " + op.getOperador() + " " + op.getOperandos().toString();
            if (textoOp.contains("msg.sender"))
                usaMsgSender = true;
            if (textoOp.contains("msg.value"))
                usaMsgValue = true;
        }
        for (Condicional cond : info.getCondicionais()) {
            if (!funcoesAtivas.contains(cond.getNomeFuncao())) continue;
            if (cond.getExpressao().contains("msg.sender"))
                usaMsgSender = true;
            if (cond.getExpressao().contains("msg.value"))
                usaMsgValue = true;
        }

        if (usaMsgSender && !lugaresVariaveis.containsKey("msg.send")) {
            Lugar msgSend = new Lugar(proximoId("P"), "msg.send", "ADDRESS", "", true);
            this.lugares.add(msgSend);
            this.lugaresVariaveis.put("msg.send", msgSend);
        }

        if (usaMsgValue && !lugaresVariaveis.containsKey("msg.value")) {
            Lugar msgVal = new Lugar(proximoId("P"), "msg.value", "UINT", "", true);
            this.lugares.add(msgVal);
            this.lugaresVariaveis.put("msg.value", msgVal);
        }

        for (FuncaoSolidity func : info.getFuncoes()) {
            if (ehFuncaoSomenteLeitura(func)) {
                continue;
            }
            if (ehFuncaoConstrutora(func)) {
                String nomeLugar = "parconstrutor";
                if (!func.getParametros().isEmpty()) {
                    String corParam = obterColorSetParametros(func.getParametros());
                    Lugar parConst = new Lugar(proximoId("P"), nomeLugar, corParam, "", false);
                    this.lugares.add(parConst);
                    this.lugaresVariaveis.put(nomeLugar, parConst);
                } else {
                    Lugar parConst = new Lugar(proximoId("P"), nomeLugar, "BOOL", "1`true", false);
                    this.lugares.add(parConst);
                    this.lugaresVariaveis.put(nomeLugar, parConst);
                }
            } else if (!func.getParametros().isEmpty()) {
                String nomeLugar = "par" + func.getNome();
                String corParam = obterColorSetParametros(func.getParametros());
                boolean isOraculo = func.getVisibilidade().equalsIgnoreCase("public")
                        || func.getVisibilidade().equalsIgnoreCase("external");
                Lugar lugarParam = new Lugar(proximoId("P"), nomeLugar, corParam, "", isOraculo);
                this.lugares.add(lugarParam);
                this.lugaresVariaveis.put(nomeLugar, lugarParam);
            }
        }
    }

    public void criarTransicoesFuncoes(ListasInfo info) {
        for (FuncaoSolidity func : info.getFuncoes()) {
            if (ehFuncaoSomenteLeitura(func)) {
                continue;
            }
            String nomeTrans = ehFuncaoConstrutora(func) ? "construtor" : func.getNome();
            Transicao trans = new Transicao(proximoId("T"), nomeTrans, "");
            this.transicoes.add(trans);
            this.transicoesFunc.put(func.getNome(), trans);
            this.gerenciadoresLocais.put(func.getNome(), new GerenciadorVariaveis());
        }
    }

    public void criarArcosFluxoDados(ListasInfo info) {
        for (FuncaoSolidity func : info.getFuncoes()) {
            if (ehFuncaoSomenteLeitura(func)) {
                continue;
            }
            Transicao trans = this.transicoesFunc.get(func.getNome());
            GerenciadorVariaveis gv = this.gerenciadoresLocais.get(func.getNome());

            // 1. Conecta lugar de parâmetros à transição
            if (ehFuncaoConstrutora(func)) {
                Lugar parConst = this.lugaresVariaveis.get("parconstrutor");
                if (parConst != null) {
                    String exprParam = mapearParametrosEntrada(func, parConst, gv);
                    this.arcos.add(new Arco(proximoId("A"), parConst.getId(), trans.getId(), exprParam));
                }
            } else if (!func.getParametros().isEmpty()) {
                Lugar lugarParam = this.lugaresVariaveis.get("par" + func.getNome());
                if (lugarParam != null) {
                    String exprParam = mapearParametrosEntrada(func, lugarParam, gv);
                    this.arcos.add(new Arco(proximoId("A"), lugarParam.getId(), trans.getId(), exprParam));
                }
            }

            // 2a. Conecta msg.send se a função utilizar msg.sender
            if (funcaoUsaMsgSender(func.getNome(), info)) {
                Lugar lugarMsg = this.lugaresVariaveis.get("msg.send");
                if (lugarMsg != null) {
                    String varMsg = gv.obterOuAlocarVariavel("msg.sender", "ADDRESS");
                    this.arcos.add(new Arco(proximoId("A"), lugarMsg.getId(), trans.getId(), "1`" + varMsg));
                }
            }

            // 2b. Conecta msg.value se a função utilizar msg.value
            if (funcaoUsaMsgValue(func.getNome(), info)) {
                Lugar lugarVal = this.lugaresVariaveis.get("msg.value");
                if (lugarVal != null) {
                    String varVal = gv.obterOuAlocarVariavel("msg.value", "UINT");
                    this.arcos.add(new Arco(proximoId("A"), lugarVal.getId(), trans.getId(), "1`" + varVal));
                }
            }

            // 3. Tratamento do Construtor vs. Funções de Negócio
            if (ehFuncaoConstrutora(func)) {
                criarArcosInicializacaoConstrutor(func, trans, gv, info);
            } else {
                criarArcosDuplosFuncao(func, trans, gv, info);
            }
        }
    }

    private void criarArcosInicializacaoConstrutor(
            FuncaoSolidity func, Transicao transConst, GerenciadorVariaveis gv, ListasInfo info) {

        List<String> listasIniciais = new ArrayList<>();
        Map<String, String> expressoesLocais = construirMapaVariaveisLocais(func.getNome(), gv, info);

        for (VariavelGlobal var : info.getVariaveisGlobais()) {
            if (ehVariavelEspecialMsg(var.getNome())) {
                continue;
            }
            Lugar lugarVar = this.lugaresVariaveis.get(var.getNome());
            if (lugarVar == null) {
                continue;
            }

            if (ehArrayDinamicoLista(var)) {
                this.arcos.add(new Arco(proximoId("A"), transConst.getId(), lugarVar.getId(), "1`[]"));
                continue;
            }

            List<OperacaoSolidity> opsAtrib = buscarTodasOperacoesVariavelNaFuncao(func.getNome(), var.getNome(), info);

            if (ehVariavelIndexada(var)) {
                List<String> tokensInit = new ArrayList<>();
                List<String> chavesInit = new ArrayList<>();

                for (OperacaoSolidity opAtrib : opsAtrib) {
                    if (!opAtrib.getVariavelDestino().contains("[")) {
                        continue;
                    }
                    if (var.isMapeamento2D()) {
                        String[] indices = extrairIndicesAcesso2D(opAtrib.getVariavelDestino());
                        if (indices != null) {
                            String t1 = mapearTipoPrimitivoSML(var.getTipoIndice());
                            String t2 = mapearTipoPrimitivoSML(var.getTipoIndice2());
                            String k1 = traduzirIndiceParaSML(indices[0], t1, gv, expressoesLocais, info);
                            String k2 = traduzirIndiceParaSML(indices[1], t2, gv, expressoesLocais, info);
                            String valSML = traduzirExpressaoDireitaSML(opAtrib, var, null, gv, expressoesLocais, info);
                            tokensInit.add("1`(" + k1 + ", " + k2 + ", " + valSML + ")");
                            chavesInit.add("(" + k1 + ", " + k2 + ")");
                        }
                    } else {
                        String chaveSol = extrairIndiceAcesso(opAtrib.getVariavelDestino());
                        String tipoIndiceSML = mapearTipoPrimitivoSML(var.getTipoIndice());
                        String varChaveSML = resolverOperandoParaSML(chaveSol, tipoIndiceSML, gv, expressoesLocais, info);
                        String valSML = traduzirExpressaoDireitaSML(opAtrib, var, null, gv, expressoesLocais, info);

                        tokensInit.add("1`(" + varChaveSML + ", " + valSML + ")");
                        chavesInit.add(varChaveSML);
                    }
                }

                if (!tokensInit.isEmpty()) {
                    this.arcos.add(new Arco(
                            proximoId("A"), transConst.getId(), lugarVar.getId(),
                            String.join(" ++ ", tokensInit)));
                    listasIniciais.add("[" + String.join(", ", chavesInit) + "]");
                } else {
                    listasIniciais.add("[]");
                }
            } else {
                OperacaoSolidity opAtrib = opsAtrib.isEmpty() ? null : opsAtrib.get(opsAtrib.size() - 1);
                String valorSaida;
                if (opAtrib != null) {
                    valorSaida = traduzirExpressaoDireitaSML(opAtrib, var, null, gv, expressoesLocais, info);
                } else if (var.getValorInicial() != null && !var.getValorInicial().trim().isEmpty()) {
                    valorSaida = formatarLiteralSML(var.getValorInicial(), var.getTipo(), info);
                } else {
                    valorSaida = obterValorPadraoPrimitivo(var.getTipo(), info);
                }
                this.arcos.add(new Arco(
                        proximoId("A"), transConst.getId(), lugarVar.getId(), "1`" + valorSaida));
            }
        }

        if (this.lugarChavesInit != null && !listasIniciais.isEmpty()) {
            String exprChavesInit;
            if (listasIniciais.size() == 1) {
                exprChavesInit = "1`" + listasIniciais.get(0);
            } else {
                exprChavesInit = "1`(" + String.join(", ", listasIniciais) + ")";
            }
            this.arcos.add(new Arco(
                    proximoId("A"), transConst.getId(), this.lugarChavesInit.getId(), exprChavesInit));
        }
    }

    private void criarArcosDuplosFuncao(
            FuncaoSolidity func, Transicao trans, GerenciadorVariaveis gv, ListasInfo info) {

        List<VariavelGlobal> varsUsadas = new ArrayList<>();
        Map<String, String> chavesSMLPorVar = new LinkedHashMap<>();
        Map<String, String[]> chaves2DSMLPorVar = new LinkedHashMap<>();
        Map<String, String> valoresAntigosSMLPorVar = new LinkedHashMap<>();
        List<String> clausulasGuarda = new ArrayList<>();
        Map<String, String> condicoesBuscaArrayPorVar = new LinkedHashMap<>();
        Map<String, String> elemBuscadoArrayPorVar = new LinkedHashMap<>();

        int contadorChave2D = 0;
        int contadorListaDin = 0;

        // 1ª Passada: Arcos de Entrada (LugarVar -> Transicao)
        for (VariavelGlobal var : info.getVariaveisGlobais()) {
            if (ehVariavelEspecialMsg(var.getNome()))
                continue;
            if (!variavelUsadaNaFuncao(var.getNome(), func.getNome(), info))
                continue;

            Lugar lugarVar = this.lugaresVariaveis.get(var.getNome());
            if (lugarVar == null)
                continue;

            varsUsadas.add(var);
            String exprEntrada;

            if (ehArrayDinamicoLista(var)) {
                String tipoListaSML = lugarVar.getColorSet();
                String varLista = "ARR_" + (++contadorListaDin);
                gv.registrarVariavelExplicita(var.getNome(), varLista, tipoListaSML);
                valoresAntigosSMLPorVar.put(var.getNome(), varLista);
                exprEntrada = "1`" + varLista;

                // Se houver busca linear (for + if arr[i].campo == ...), resolve o elemento buscado
                String elemBuscado = extrairElementoBuscaArrayDinamico(var, func.getNome(), gv, info);
                if (elemBuscado != null) {
                    elemBuscadoArrayPorVar.put(var.getNome(), elemBuscado);
                    condicoesBuscaArrayPorVar.put(var.getNome(), "(mem " + varLista + " " + elemBuscado + ")");
                }
            } else if (var.isMapeamento2D()) {
                String[] indicesSol = descobrirExpressoesIndice2D(var.getNome(), func.getNome(), info);
                String t1 = mapearTipoPrimitivoSML(var.getTipoIndice());
                String t2 = mapearTipoPrimitivoSML(var.getTipoIndice2());

                String exprIdx1SML = traduzirIndiceParaSML(indicesSol[0], t1, gv, Collections.emptyMap(), info);
                String exprIdx2SML = traduzirIndiceParaSML(indicesSol[1], t2, gv, Collections.emptyMap(), info);

                String k1Var = exprIdx1SML;
                if (!ehIdentificadorSimplesSML(exprIdx1SML)) {
                    k1Var = "K_" + (++contadorChave2D);
                    gv.registrarVariavelExplicita("__k2d_" + var.getNome() + "_1", k1Var, t1);
                    clausulasGuarda.add(k1Var + " = (" + exprIdx1SML + ")");
                }

                String k2Var = exprIdx2SML;
                if (!ehIdentificadorSimplesSML(exprIdx2SML)) {
                    k2Var = "K_" + (++contadorChave2D);
                    gv.registrarVariavelExplicita("__k2d_" + var.getNome() + "_2", k2Var, t2);
                    clausulasGuarda.add(k2Var + " = (" + exprIdx2SML + ")");
                }

                String tipoValorSML = mapearTipoPrimitivoSML(var.getTipo());
                String chaveAcessoCompleta = var.getNome() + "[" + indicesSol[0] + "][" + indicesSol[1] + "]";
                String varValorAntigoSML = gv.obterOuAlocarVariavel(chaveAcessoCompleta, tipoValorSML);

                chaves2DSMLPorVar.put(var.getNome(), new String[] { k1Var, k2Var });
                valoresAntigosSMLPorVar.put(var.getNome(), varValorAntigoSML);
                exprEntrada = "1`(" + k1Var + ", " + k2Var + ", " + varValorAntigoSML + ")";

                // Registra metadados para subrede de inicialização sob demanda 2D
                Set<String> varsNosIndices = new LinkedHashSet<>();
                coletarVariaveisConhecidasNaExpressao(exprIdx1SML, gv, varsNosIndices);
                coletarVariaveisConhecidasNaExpressao(exprIdx2SML, gv, varsNosIndices);
                Map<String, String> tiposVars = new LinkedHashMap<>();
                Map<String, String> mapaCor = gv.getMapaVariavelParaCor();
                for (String v : varsNosIndices) {
                    if (mapaCor.containsKey(v)) {
                        tiposVars.put(v, mapaCor.get(v));
                    }
                }
                this.acessos2D.add(new Acesso2D(
                        var.getNome(), trans.getId(), exprIdx1SML, exprIdx2SML, varsNosIndices, tiposVars));
            } else if (ehVariavelIndexada(var)) {
                String chaveSol = descobrirExpressaoIndiceUsada(var.getNome(), func.getNome(), info);
                String tipoIndiceSML = mapearTipoPrimitivoSML(var.getTipoIndice());
                String varChaveSML = resolverOperandoParaSML(chaveSol, tipoIndiceSML, gv, Collections.emptyMap(), info);

                String tipoValorSML = mapearTipoPrimitivoSML(var.getTipo());
                String varValorAntigoSML = gv.obterOuAlocarVariavel(
                        var.getNome() + "[" + chaveSol + "]", tipoValorSML);

                chavesSMLPorVar.put(var.getNome(), varChaveSML);
                valoresAntigosSMLPorVar.put(var.getNome(), varValorAntigoSML);
                exprEntrada = "1`(" + varChaveSML + ", " + varValorAntigoSML + ")";
            } else {
                String tipoSML = mapearTipoPrimitivoSML(var.getTipo());
                String varValorAntigoSML = gv.obterOuAlocarVariavel(var.getNome(), tipoSML);
                valoresAntigosSMLPorVar.put(var.getNome(), varValorAntigoSML);
                exprEntrada = "1`" + varValorAntigoSML;
            }

            this.arcos.add(new Arco(proximoId("A"), lugarVar.getId(), trans.getId(), exprEntrada));
        }

        if (!clausulasGuarda.isEmpty()) {
            String guardaExistente = trans.getGuard() != null ? trans.getGuard().trim() : "";
            String novaClausula = String.join(" andalso ", clausulasGuarda);
            if (guardaExistente.isEmpty()) {
                trans.setGuard("[" + novaClausula + "]");
            } else {
                String semColchetes = guardaExistente.replaceAll("^\\[|\\]$", "").trim();
                trans.setGuard("[" + semColchetes + " andalso " + novaClausula + "]");
            }
        }

        // Resolve variáveis locais declaradas dentro da função como expressões matemáticas SML
        Map<String, String> expressoesLocais = construirMapaVariaveisLocais(func.getNome(), gv, info);

        // 2ª Passada: Arcos de Saída (Transicao -> LugarVar)
        for (VariavelGlobal var : varsUsadas) {
            Lugar lugarVar = this.lugaresVariaveis.get(var.getNome());
            String varValorAntigoSML = valoresAntigosSMLPorVar.get(var.getNome());

            if (ehArrayDinamicoLista(var)) {
                String exprSaidaLista = construirExpressaoSaidaArrayDinamico(
                        func, var, varValorAntigoSML, elemBuscadoArrayPorVar, condicoesBuscaArrayPorVar,
                        gv, expressoesLocais, info);
                this.arcos.add(new Arco(proximoId("A"), trans.getId(), lugarVar.getId(), exprSaidaLista));
                continue;
            }

            OperacaoSolidity op = buscarOperacaoVariavelNaFuncao(func.getNome(), var.getNome(), info);
            String varChaveSML = chavesSMLPorVar.get(var.getNome());
            String[] varChaves2D = chaves2DSMLPorVar.get(var.getNome());

            String exprSaida = construirExpressaoSaidaVariavel(
                    func, var, op, varChaveSML, varChaves2D, varValorAntigoSML,
                    condicoesBuscaArrayPorVar, gv, expressoesLocais, info);
            this.arcos.add(new Arco(proximoId("A"), trans.getId(), lugarVar.getId(), exprSaida));
        }
    }

    private boolean ehIdentificadorSimplesSML(String expr) {
        return expr != null && expr.trim().matches("[A-Z][A-Z0-9_]*");
    }

    private void coletarVariaveisConhecidasNaExpressao(String expr, GerenciadorVariaveis gv, Set<String> destino) {
        if (expr == null) return;
        Map<String, String> mapaCor = gv.getMapaVariavelParaCor();
        Matcher m = Pattern.compile("\\b([A-Z][A-Z0-9_]*)\\b").matcher(expr);
        while (m.find()) {
            String token = m.group(1);
            if (mapaCor.containsKey(token)) {
                destino.add(token);
            }
        }
    }

    /**
     * Traduz um índice de acesso (ex.: `uint8(c)`, `msg.sender`, `idProduto`) para SML.
     * Converte casts de enum (ex.: `uint8(c)`) em chamadas `ord_<ENUM> <varSML>`.
     */
    private String traduzirIndiceParaSML(
            String exprIndice,
            String tipoIndiceSML,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        String limpo = exprIndice.trim();
        Matcher mCast = Pattern.compile("^u?int\\d*\\(([^()]+)\\)$").matcher(limpo);
        if (mCast.matches()) {
            String interno = mCast.group(1).trim();
            String varInternaSML = gv.buscarVariavelSML(interno);
            if (varInternaSML != null) {
                String corInterna = gv.getMapaVariavelParaCor().get(varInternaSML);
                if (corInterna != null && ehTipoEnumSML(corInterna, info)) {
                    return "ord_" + corInterna + " " + varInternaSML;
                }
                return varInternaSML;
            }
            // Literal de enum como uint8(Cliente.C1)
            if (interno.contains(".")) {
                String[] partes = interno.split("\\.");
                if (partes.length == 2) {
                    for (EnumSolidity en : info.getEnums()) {
                        if (en.getNome().equals(partes[0])) {
                            int idx = en.getValores().indexOf(partes[1]);
                            if (idx >= 0) return String.valueOf(idx);
                        }
                    }
                }
            }
            return resolverOperandoParaSML(interno, tipoIndiceSML, gv, expressoesLocais, info);
        }

        return resolverOperandoParaSML(limpo, tipoIndiceSML, gv, expressoesLocais, info);
    }

    private boolean ehTipoEnumSML(String colorSet, ListasInfo info) {
        if (colorSet == null || info == null || info.getEnums() == null) return false;
        for (EnumSolidity en : info.getEnums()) {
            if (en.getNome().equalsIgnoreCase(colorSet)) {
                return true;
            }
        }
        return false;
    }

    private String extrairElementoBuscaArrayDinamico(
            VariavelGlobal varArray, String nomeFuncao, GerenciadorVariaveis gv, ListasInfo info) {

        StructSolidity struct = buscarStructPorNome(varArray.getTipo(), info);
        for (Condicional cond : buscarCondicionaisDaFuncao(nomeFuncao, info)) {
            if (!cond.getTipo().equalsIgnoreCase("if")) continue;
            String expr = cond.getExpressao();
            if (!expr.contains(varArray.getNome() + "[")) continue;

            if (struct != null && !struct.getCampos().isEmpty()) {
                List<String> valoresCampos = new ArrayList<>();
                boolean todosEncontrados = true;
                for (Map.Entry<String, String> campo : struct.getCampos().entrySet()) {
                    String nomeCampo = campo.getKey();
                    Pattern pCampo = Pattern.compile(
                            Pattern.quote(varArray.getNome()) + "\\[[^\\]]+\\]\\." + Pattern.quote(nomeCampo)
                                    + "\\s*==\\s*([a-zA-Z0-9_.]+)");
                    Matcher m = pCampo.matcher(expr);
                    if (m.find()) {
                        String rhs = m.group(1).trim();
                        String tipoCampoSML = mapearTipoPrimitivoSML(campo.getValue());
                        valoresCampos.add(resolverOperandoParaSML(rhs, tipoCampoSML, gv, Collections.emptyMap(), info));
                    } else {
                        todosEncontrados = false;
                        break;
                    }
                }
                if (todosEncontrados && !valoresCampos.isEmpty()) {
                    return valoresCampos.size() == 1
                            ? valoresCampos.get(0)
                            : "(" + String.join(", ", valoresCampos) + ")";
                }
            } else {
                Pattern pElem = Pattern.compile(
                        Pattern.quote(varArray.getNome()) + "\\[[^\\]]+\\]\\s*==\\s*([a-zA-Z0-9_.]+)");
                Matcher m = pElem.matcher(expr);
                if (m.find()) {
                    String rhs = m.group(1).trim();
                    String tipoElemSML = mapearTipoPrimitivoSML(varArray.getTipo());
                    return resolverOperandoParaSML(rhs, tipoElemSML, gv, Collections.emptyMap(), info);
                }
            }
        }
        return null;
    }

    private String construirExpressaoSaidaArrayDinamico(
            FuncaoSolidity func,
            VariavelGlobal var,
            String varListaSML,
            Map<String, String> elemBuscadoPorVar,
            Map<String, String> condicoesBuscaArrayPorVar,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        String tokenOriginal = "1`" + varListaSML;
        String exprListaModificada = varListaSML;

        List<OperacaoSolidity> ops = buscarTodasOperacoesVariavelNaFuncao(func.getNome(), var.getNome(), info);
        boolean temPop = false;
        OperacaoSolidity opPush = null;

        for (OperacaoSolidity op : ops) {
            if ("POP".equals(op.getOperador())) {
                temPop = true;
            } else if ("PUSH".equals(op.getOperador())) {
                opPush = op;
            }
        }

        if (temPop) {
            String elemBuscado = elemBuscadoPorVar.get(var.getNome());
            if (elemBuscado != null) {
                exprListaModificada = "(remove_swap " + elemBuscado + " " + exprListaModificada + ")";
            }
        }

        if (opPush != null && !opPush.getOperandos().isEmpty()) {
            String argPush = opPush.getOperandos().get(0).trim();
            String elemPushSML = traduzirConstrutorStructOuExprSML(argPush, var.getTipo(), gv, expressoesLocais, info);
            exprListaModificada = "(sml_append " + exprListaModificada + " [" + elemPushSML + "])";
        }

        if (exprListaModificada.equals(varListaSML)) {
            return tokenOriginal;
        }

        String tokenModificado = "1`" + exprListaModificada;
        String condCompleta = construirCondicaoCombinadaSML(
                func.getNome(), condicoesBuscaArrayPorVar, gv, expressoesLocais, info);

        if (condCompleta == null || condCompleta.isEmpty()) {
            return tokenModificado;
        }
        return "if " + condCompleta + " then " + tokenModificado + " else " + tokenOriginal;
    }

    private String traduzirConstrutorStructOuExprSML(
            String exprSol,
            String tipoAlvoSol,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        String limpo = exprSol.trim();
        StructSolidity struct = buscarStructPorNome(tipoAlvoSol, info);
        if (struct != null) {
            Matcher m = Pattern.compile("^" + Pattern.quote(struct.getNome()) + "\\s*\\((.*)\\)$").matcher(limpo);
            if (m.matches()) {
                String[] args = m.group(1).split(",");
                List<String> tiposCampos = new ArrayList<>(struct.getCampos().values());
                List<String> elemsSML = new ArrayList<>();
                for (int i = 0; i < args.length; i++) {
                    String tipoC = (i < tiposCampos.size()) ? mapearTipoPrimitivoSML(tiposCampos.get(i)) : "UINT";
                    elemsSML.add(resolverOperandoParaSML(args[i].trim(), tipoC, gv, expressoesLocais, info));
                }
                return elemsSML.size() == 1 ? elemsSML.get(0) : "(" + String.join(", ", elemsSML) + ")";
            }
        }
        return traduzirExpressaoMatematicaSML(limpo, mapearTipoPrimitivoSML(tipoAlvoSol), gv, expressoesLocais, info);
    }

    private StructSolidity buscarStructPorNome(String nome, ListasInfo info) {
        if (nome == null || info == null || info.getStructs() == null) return null;
        for (StructSolidity st : info.getStructs()) {
            if (st.getNome().equalsIgnoreCase(nome.trim())) {
                return st;
            }
        }
        return null;
    }

    private Map<String, String> construirMapaVariaveisLocais(
            String nomeFuncao, GerenciadorVariaveis gv, ListasInfo info) {

        Map<String, String> expressoesLocais = new LinkedHashMap<>();
        for (OperacaoSolidity op : info.getOperacoes()) {
            if (!op.getNomeFuncao().equals(nomeFuncao))
                continue;

            String destBruto = op.getVariavelDestino().trim();
            String destLimpo = limparPrefixoTipoLocal(destBruto, info);

            if (ehVariavelGlobalDoContrato(destLimpo, info) || ehVariavelEspecialMsg(destLimpo)) {
                continue;
            }
            if ("PUSH".equals(op.getOperador()) || "POP".equals(op.getOperador())) {
                continue;
            }

            String rhsSol = op.getOperandos().isEmpty()
                    ? op.getOperador()
                    : op.getOperandos().get(op.getOperandos().size() - 1);

            // Ignora variáveis auxiliares de busca linear (index = type(uint256).max, i = 0, index = i)
            if (rhsSol.contains("type(") || (destLimpo.equals("i") && rhsSol.equals("0"))
                    || (destLimpo.equals("index") && rhsSol.equals("i"))) {
                continue;
            }

            String exprSML = traduzirExpressaoMatematicaSML(rhsSol, "UINT", gv, expressoesLocais, info);
            if (exprSML.contains("+") || exprSML.contains("-") || exprSML.contains("*")
                    || exprSML.contains("div") || exprSML.contains("mod")) {
                exprSML = "(" + exprSML + ")";
            }
            expressoesLocais.put(destLimpo, exprSML);
            if (!destBruto.equals(destLimpo)) {
                expressoesLocais.put(destBruto, exprSML);
            }
        }
        return expressoesLocais;
    }

    private boolean ehVariavelGlobalDoContrato(String expr, ListasInfo info) {
        String e = expr.trim();
        for (VariavelGlobal var : info.getVariaveisGlobais()) {
            if (e.equals(var.getNome()) || e.startsWith(var.getNome() + "[")) {
                return true;
            }
        }
        return false;
    }

    private String limparPrefixoTipoLocal(String ident, ListasInfo info) {
        if (ident == null || ident.isEmpty())
            return "";
        String s = ident.trim();
        if (ehVariavelGlobalDoContrato(s, info))
            return s;

        String limpo = s.replaceFirst(
                "^(u?int(8|16|24|32|40|48|56|64|72|80|88|96|104|112|120|128|136|144|152|160|168|176|184|192|200|208|216|224|232|240|248|256)?|bool|address(payable)?|string|bytes(1|2|3|4|5|6|7|8|9|10|11|12|13|14|15|16|17|18|19|20|21|22|23|24|25|26|27|28|29|30|31|32)?)(memory|storage|calldata)?",
                "").trim();
        return limpo.isEmpty() ? s : limpo;
    }

    public void criarArcosDeChamadas(ListasInfo info) {
        for (ChamadaFuncao call : info.getChamadas()) {
            String nomeA = call.getNomeFuncaoChamadora();
            String nomeB = call.getNomeFuncaoAlvo();

            Transicao transChamadora = this.transicoesFunc.get(nomeA);
            Lugar lugarDestino = this.lugaresVariaveis.get("par" + nomeB);
            String funcEscopo = nomeA;

            if (lugarDestino == null && this.lugaresVariaveis.containsKey("par" + nomeA)
                    && this.transicoesFunc.containsKey(nomeB)) {
                transChamadora = this.transicoesFunc.get(nomeB);
                lugarDestino = this.lugaresVariaveis.get("par" + nomeA);
                funcEscopo = nomeB;
            }

            if (transChamadora == null || lugarDestino == null
                    || transChamadora.getName().equals("par" + lugarDestino.getName())) {
                continue;
            }
            if (lugarDestino.getName().equals("par" + transChamadora.getName())) {
                continue;
            }

            GerenciadorVariaveis gv = this.gerenciadoresLocais.get(funcEscopo);
            Map<String, String> expressoesLocais = construirMapaVariaveisLocais(funcEscopo, gv, info);
            List<String> argsSML = new ArrayList<>();
            for (String argSol : call.getArgumentos()) {
                String varSML = gv.buscarVariavelSML(argSol.trim());
                if (varSML == null) {
                    varSML = traduzirExpressaoMatematicaSML(argSol.trim(), "UINT", gv, expressoesLocais, info);
                }
                argsSML.add(varSML);
            }

            String tokenChamada = argsSML.size() == 1
                    ? "1`" + argsSML.get(0)
                    : "1`(" + String.join(", ", argsSML) + ")";

            String condCompleta = construirCondicaoCombinadaSML(
                    funcEscopo, Collections.emptyMap(), gv, expressoesLocais, info);
            String exprArcoChamada = (condCompleta == null || condCompleta.isEmpty())
                    ? tokenChamada
                    : "if " + condCompleta + " then " + tokenChamada + " else empty";

            this.arcos.add(new Arco(
                    proximoId("A"), transChamadora.getId(), lugarDestino.getId(), exprArcoChamada));
        }
    }

    public void criarSubredeInicializacaoSobDemanda(ListasInfo info) {
        if (this.lugarChavesInit == null || this.variaveisIndexadas.isEmpty()) {
            return;
        }

        Set<String> initsCriados = new HashSet<>();
        int totalIndexadas = this.variaveisIndexadas.size();
        List<Arco> arcosAtuais = new ArrayList<>(this.arcos);

        // 1. Subrede de inicialização para variáveis indexadas 1D
        for (VariavelGlobal varIndexada : this.variaveisIndexadas) {
            if (varIndexada.isMapeamento2D()) {
                continue;
            }
            Lugar lugarMap = this.lugaresVariaveis.get(varIndexada.getNome());
            if (lugarMap == null)
                continue;

            int posNaTupla = this.indiceVariavelNaTupla.get(varIndexada.getNome());
            String varListaAlvo = this.variavelListaPorVar.get(varIndexada.getNome());
            String tipoListaAlvo = this.tipoListaPorVar.get(varIndexada.getNome());
            String valorPadraoElem = obterValorPadraoPrimitivo(varIndexada.getTipo(), info);

            for (Arco arcoLeitura : arcosAtuais) {
                if (!arcoLeitura.getSourceId().equals(lugarMap.getId()))
                    continue;

                String idTransicao = arcoLeitura.getTargetId();
                String varChaveK = extrairPrimeiroElementoTuplaSML(arcoLeitura.getExpression());
                if (varChaveK == null || varChaveK.isEmpty())
                    continue;

                Arco arcoFornecedor = buscarArcoFornecedorDaChave(
                        idTransicao, lugarMap.getId(), varChaveK, arcosAtuais);
                if (arcoFornecedor == null)
                    continue;

                String idLugarOrigem = arcoFornecedor.getSourceId();
                String exprOrigem = arcoFornecedor.getExpression();

                String chaveUnicaInit = varIndexada.getNome() + ":" + idLugarOrigem + ":" + varChaveK;
                if (initsCriados.contains(chaveUnicaInit))
                    continue;
                initsCriados.add(chaveUnicaInit);

                String nomeTransInit = "init_" + varIndexada.getNome() + "_" + varChaveK;
                String guardaSML = "[not (mem " + varListaAlvo + " " + varChaveK + ")]";
                Transicao transInit = new Transicao(proximoId("T"), nomeTransInit, guardaSML);
                this.transicoes.add(transInit);

                GerenciadorVariaveis gvInit = new GerenciadorVariaveis();
                gvInit.registrarVariavelExplicita(varListaAlvo, varListaAlvo, tipoListaAlvo);
                this.gerenciadoresLocais.put(nomeTransInit, gvInit);

                this.arcos.add(new Arco(proximoId("A"), idLugarOrigem, transInit.getId(), exprOrigem));
                this.arcos.add(new Arco(proximoId("A"), transInit.getId(), idLugarOrigem, exprOrigem));

                String exprConsumoChaves = construirTuplaListasConsumo(totalIndexadas);
                String exprProducaoChaves = construirTuplaListasAtualizada(
                        totalIndexadas, posNaTupla, varChaveK);
                this.arcos.add(new Arco(
                        proximoId("A"), this.lugarChavesInit.getId(), transInit.getId(), exprConsumoChaves));
                this.arcos.add(new Arco(
                        proximoId("A"), transInit.getId(), this.lugarChavesInit.getId(), exprProducaoChaves));

                String exprNovoElemento = "1`(" + varChaveK + ", " + valorPadraoElem + ")";
                this.arcos.add(new Arco(
                        proximoId("A"), transInit.getId(), lugarMap.getId(), exprNovoElemento));
            }
        }

        // 2. Subrede de inicialização para variáveis indexadas 2D (mapping aninhado)
        int init2DSeq = 0;
        for (Acesso2D acesso : this.acessos2D) {
            VariavelGlobal varIndexada = null;
            for (VariavelGlobal v : this.variaveisIndexadas) {
                if (v.getNome().equals(acesso.nomeVar)) {
                    varIndexada = v;
                    break;
                }
            }
            if (varIndexada == null) continue;

            Lugar lugarMap = this.lugaresVariaveis.get(varIndexada.getNome());
            if (lugarMap == null) continue;

            // Encontra o(s) arco(s) de entrada na transição que fornecem as variáveis usadas nos índices
            List<Arco> arcosFornecedores = new ArrayList<>();
            for (Arco a : arcosAtuais) {
                if (!a.getTargetId().equals(acesso.idTransicao) || a.getSourceId().equals(lugarMap.getId())) {
                    continue;
                }
                for (String v : acesso.varsUsadas) {
                    if (expressaoContemVariavelSML(a.getExpression(), v)) {
                        arcosFornecedores.add(a);
                        break;
                    }
                }
            }
            if (arcosFornecedores.isEmpty()) continue;

            StringBuilder sigFornecedores = new StringBuilder();
            for (Arco af : arcosFornecedores) {
                sigFornecedores.append(af.getSourceId()).append(",");
            }
            String chaveUnica = varIndexada.getNome() + ":" + sigFornecedores
                    + ":" + acesso.exprIdx1SML + ":" + acesso.exprIdx2SML;
            if (initsCriados.contains(chaveUnica)) continue;
            initsCriados.add(chaveUnica);

            int posNaTupla = this.indiceVariavelNaTupla.get(varIndexada.getNome());
            String varListaAlvo = this.variavelListaPorVar.get(varIndexada.getNome());
            String tipoListaAlvo = this.tipoListaPorVar.get(varIndexada.getNome());
            String valorPadraoElem = obterValorPadraoPrimitivo(varIndexada.getTipo(), info);

            String parChaves = "(" + acesso.exprIdx1SML + ", " + acesso.exprIdx2SML + ")";
            String nomeTransInit = "init_" + varIndexada.getNome() + "_" + (++init2DSeq);
            String guardaSML = "[not (mem " + varListaAlvo + " " + parChaves + ")]";

            Transicao transInit = new Transicao(proximoId("T"), nomeTransInit, guardaSML);
            this.transicoes.add(transInit);

            GerenciadorVariaveis gvInit = new GerenciadorVariaveis();
            gvInit.registrarVariavelExplicita(varListaAlvo, varListaAlvo, tipoListaAlvo);
            for (Map.Entry<String, String> tv : acesso.tiposVars.entrySet()) {
                gvInit.registrarVariavelExplicita(tv.getKey(), tv.getKey(), tv.getValue());
            }
            this.gerenciadoresLocais.put(nomeTransInit, gvInit);

            for (Arco af : arcosFornecedores) {
                this.arcos.add(new Arco(proximoId("A"), af.getSourceId(), transInit.getId(), af.getExpression()));
                this.arcos.add(new Arco(proximoId("A"), transInit.getId(), af.getSourceId(), af.getExpression()));
            }

            String exprConsumoChaves = construirTuplaListasConsumo(totalIndexadas);
            String exprProducaoChaves = construirTuplaListasAtualizada(totalIndexadas, posNaTupla, parChaves);
            this.arcos.add(new Arco(
                    proximoId("A"), this.lugarChavesInit.getId(), transInit.getId(), exprConsumoChaves));
            this.arcos.add(new Arco(
                    proximoId("A"), transInit.getId(), this.lugarChavesInit.getId(), exprProducaoChaves));

            String exprNovoElemento = "1`(" + acesso.exprIdx1SML + ", " + acesso.exprIdx2SML + ", " + valorPadraoElem + ")";
            this.arcos.add(new Arco(
                    proximoId("A"), transInit.getId(), lugarMap.getId(), exprNovoElemento));
        }
    }

    private String construirTuplaListasConsumo(int k) {
        if (k == 1) {
            return "1`L1";
        }
        List<String> elems = new ArrayList<>();
        for (int i = 1; i <= k; i++) {
            elems.add("L" + i);
        }
        return "1`(" + String.join(", ", elems) + ")";
    }

    private String construirTuplaListasAtualizada(int k, int indiceAlvo, String varChaveK) {
        if (k == 1) {
            return "1`(" + varChaveK + " :: L1)";
        }
        List<String> elems = new ArrayList<>();
        for (int i = 0; i < k; i++) {
            String nomeLista = "L" + (i + 1);
            if (i == indiceAlvo) {
                elems.add(varChaveK + " :: " + nomeLista);
            } else {
                elems.add(nomeLista);
            }
        }
        return "1`(" + String.join(", ", elems) + ")";
    }

    private Arco buscarArcoFornecedorDaChave(
            String idTransicao, String idLugarMap, String varChaveK, List<Arco> todosArcos) {
        for (Arco a : todosArcos) {
            if (a.getTargetId().equals(idTransicao) && !a.getSourceId().equals(idLugarMap)) {
                if (expressaoContemVariavelSML(a.getExpression(), varChaveK)) {
                    return a;
                }
            }
        }
        return null;
    }

    private boolean expressaoContemVariavelSML(String expr, String varSML) {
        String limpa = expr.replace("1`", "").replace("(", "").replace(")", "");
        String[] partes = limpa.split(",");
        for (String p : partes) {
            if (p.trim().equals(varSML))
                return true;
        }
        return false;
    }

    private String extrairPrimeiroElementoTuplaSML(String expr) {
        int abre = expr.indexOf('(');
        int virgula = expr.indexOf(',');
        if (abre != -1 && virgula != -1 && virgula > abre) {
            return expr.substring(abre + 1, virgula).trim();
        }
        return null;
    }

    private String mapearParametrosEntrada(FuncaoSolidity func, Lugar lugarParam, GerenciadorVariaveis gv) {
        if (func.getParametros().isEmpty()) {
            String varBool = gv.obterOuAlocarVariavel("parconstrutor", "BOOL");
            return "1`" + varBool;
        }
        List<String> vars = new ArrayList<>();
        for (Map.Entry<String, String> entry : func.getParametros().entrySet()) {
            String nomeParam = entry.getKey();
            String tipoSML = mapearTipoPrimitivoSML(entry.getValue());
            vars.add(gv.obterOuAlocarVariavel(nomeParam, tipoSML));
        }
        if (vars.size() == 1) {
            return "1`" + vars.get(0);
        }
        return "1`(" + String.join(", ", vars) + ")";
    }

    private String construirExpressaoSaidaVariavel(
            FuncaoSolidity func,
            VariavelGlobal var,
            OperacaoSolidity op,
            String varChaveSML,
            String[] varChaves2D,
            String varValorAntigoSML,
            Map<String, String> condicoesBuscaArrayPorVar,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        String tokenOriginal;
        if (var.isMapeamento2D() && varChaves2D != null) {
            tokenOriginal = "1`(" + varChaves2D[0] + ", " + varChaves2D[1] + ", " + varValorAntigoSML + ")";
        } else if (ehVariavelIndexada(var)) {
            tokenOriginal = "1`(" + varChaveSML + ", " + varValorAntigoSML + ")";
        } else {
            tokenOriginal = "1`" + varValorAntigoSML;
        }

        if (op == null) {
            return tokenOriginal;
        }

        String novoValorSML = traduzirExpressaoDireitaSML(op, var, varValorAntigoSML, gv, expressoesLocais, info);
        String tokenModificado;
        if (var.isMapeamento2D() && varChaves2D != null) {
            tokenModificado = "1`(" + varChaves2D[0] + ", " + varChaves2D[1] + ", " + novoValorSML + ")";
        } else if (ehVariavelIndexada(var)) {
            tokenModificado = "1`(" + varChaveSML + ", " + novoValorSML + ")";
        } else {
            if (novoValorSML.contains("+") || novoValorSML.contains("-")
                    || novoValorSML.contains("*") || novoValorSML.contains("div")
                    || novoValorSML.contains("mod")) {
                tokenModificado = "1`(" + novoValorSML + ")";
            } else {
                tokenModificado = "1`" + novoValorSML;
            }
        }

        String condCompleta = construirCondicaoCombinadaSML(
                func.getNome(), condicoesBuscaArrayPorVar, gv, expressoesLocais, info);
        if (condCompleta == null || condCompleta.isEmpty()) {
            return tokenModificado;
        }

        return "if " + condCompleta + " then " + tokenModificado + " else " + tokenOriginal;
    }

    /**
     * Combina todas as pré-condições (`require`, `assert`, `if_revert`) de uma função
     * em uma única expressão booleana Standard ML usando `andalso`.
     */
    private String construirCondicaoCombinadaSML(
            String nomeFuncao,
            Map<String, String> condicoesBuscaArrayPorVar,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        List<Condicional> conds = buscarCondicionaisDaFuncao(nomeFuncao, info);
        if (conds.isEmpty()) {
            return "";
        }

        List<String> partes = new ArrayList<>();
        for (Condicional c : conds) {
            String exprBruta = c.getExpressao() != null ? c.getExpressao().trim() : "";
            if (exprBruta.isEmpty()) continue;

            // Ignora o `if` interno de busca linear em array dinâmico (tratado pelo `require(index != type(...))`)
            if (c.getTipo().equalsIgnoreCase("if") && ehCondicaoBuscaArrayDinamico(exprBruta)) {
                continue;
            }

            // Traduz `require(index != type(uint256).max)` para `(mem ARR_x elem)`
            if ((c.getTipo().equalsIgnoreCase("require") || c.getTipo().equalsIgnoreCase("assert"))
                    && exprBruta.contains("index") && exprBruta.contains("type(")
                    && !condicoesBuscaArrayPorVar.isEmpty()) {
                partes.addAll(condicoesBuscaArrayPorVar.values());
                continue;
            }

            String condSML = traduzirCondicaoParaSML(exprBruta, gv, expressoesLocais, info);
            if (c.getTipo().equalsIgnoreCase("if_revert") || c.getTipo().equalsIgnoreCase("if")) {
                partes.add("(not (" + condSML + "))");
            } else {
                partes.add("(" + condSML + ")");
            }
        }

        if (partes.isEmpty()) {
            return "";
        }
        if (partes.size() == 1) {
            String unica = partes.get(0);
            if (unica.startsWith("(") && unica.endsWith(")")) {
                return unica.substring(1, unica.length() - 1);
            }
            return unica;
        }
        return String.join(" andalso ", partes);
    }

    private boolean ehCondicaoBuscaArrayDinamico(String expr) {
        for (String nomeArr : this.arraysDinamicosLista) {
            if (expr.contains(nomeArr + "[")) {
                return true;
            }
        }
        return false;
    }

    private String traduzirExpressaoDireitaSML(
            OperacaoSolidity op,
            VariavelGlobal var,
            String varValorAntigoSML,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        String opStr = op.getOperador().trim();
        String tipoAlvoSML = mapearTipoPrimitivoSML(var.getTipo());

        if (opStr.equals("+=")) {
            String rhs = op.getOperandos().isEmpty() ? "0" : op.getOperandos().get(op.getOperandos().size() - 1);
            String rhsSML = traduzirExpressaoMatematicaSML(rhs, tipoAlvoSML, gv, expressoesLocais, info);
            return varValorAntigoSML + "+" + rhsSML;
        } else if (opStr.equals("-=")) {
            String rhs = op.getOperandos().isEmpty() ? "0" : op.getOperandos().get(op.getOperandos().size() - 1);
            String rhsSML = traduzirExpressaoMatematicaSML(rhs, tipoAlvoSML, gv, expressoesLocais, info);
            return varValorAntigoSML + "-" + rhsSML;
        } else {
            if (!op.getOperandos().isEmpty()) {
                String rhs = op.getOperandos().get(op.getOperandos().size() - 1);
                return traduzirExpressaoMatematicaSML(rhs, tipoAlvoSML, gv, expressoesLocais, info);
            }
            return traduzirExpressaoMatematicaSML(opStr, tipoAlvoSML, gv, expressoesLocais, info);
        }
    }

    private String traduzirExpressaoMatematicaSML(
            String exprSol,
            String tipoPadraoSML,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        if (exprSol == null || exprSol.trim().isEmpty())
            return "0";
        String limpa = exprSol.trim();

        if (expressoesLocais != null && expressoesLocais.containsKey(limpa)) {
            return expressoesLocais.get(limpa);
        }
        if (gv.buscarVariavelSML(limpa) != null) {
            return gv.buscarVariavelSML(limpa);
        }

        List<String> tokens = tokenizarExpressaoMatematica(limpa);
        if (tokens.size() == 1) {
            return resolverOperandoParaSML(tokens.get(0), tipoPadraoSML, gv, expressoesLocais, info);
        }

        StringBuilder sb = new StringBuilder();
        for (String tk : tokens) {
            String t = tk.trim();
            if (t.isEmpty())
                continue;

            switch (t) {
                case "+":
                case "-":
                case "*":
                    sb.append(" ").append(t).append(" ");
                    break;
                case "/":
                    sb.append(" div ");
                    break;
                case "%":
                    sb.append(" mod ");
                    break;
                case "(":
                case ")":
                    sb.append(t);
                    break;
                default:
                    sb.append(resolverOperandoParaSML(t, tipoPadraoSML, gv, expressoesLocais, info));
                    break;
            }
        }
        return sb.toString().trim();
    }

    private List<String> tokenizarExpressaoMatematica(String expr) {
        List<String> tokens = new ArrayList<>();
        StringBuilder atual = new StringBuilder();
        int nivelColchetes = 0;

        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == '[') {
                nivelColchetes++;
                atual.append(c);
            } else if (c == ']') {
                if (nivelColchetes > 0)
                    nivelColchetes--;
                atual.append(c);
            } else if (nivelColchetes == 0
                    && (c == '+' || c == '-' || c == '*' || c == '/' || c == '%' || c == '(' || c == ')')) {
                if (atual.length() > 0) {
                    tokens.add(atual.toString().trim());
                    atual.setLength(0);
                }
                tokens.add(String.valueOf(c));
            } else {
                atual.append(c);
            }
        }
        if (atual.length() > 0) {
            tokens.add(atual.toString().trim());
        }
        return tokens;
    }

    /**
     * Substitui um identificador/expressão Solidity por seu símbolo SML respeitando fronteiras
     * de identificador (evita corromper substrings como `i` dentro de `uint256`).
     */
    private String substituirRespeitandoFronteiras(String texto, String alvo, String substituto) {
        if (alvo == null || alvo.isEmpty()) return texto;
        String padrao = "(?<![A-Za-z0-9_])" + Pattern.quote(alvo) + "(?![A-Za-z0-9_])";
        return texto.replaceAll(padrao, Matcher.quoteReplacement(substituto));
    }

    private String traduzirCondicaoParaSML(
            String exprSol,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        String s = exprSol.trim();
        s = s.replace("&&", " andalso ")
                .replace("||", " orelse ")
                .replace("==", "=")
                .replace("!=", "<>")
                .replace("address(0)", "\"0x0\"");

        // 1. Substitui variáveis locais caso estejam presentes na condição
        if (expressoesLocais != null) {
            List<Map.Entry<String, String>> locaisOrd = new ArrayList<>(expressoesLocais.entrySet());
            locaisOrd.sort((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()));
            for (Map.Entry<String, String> entry : locaisOrd) {
                s = substituirRespeitandoFronteiras(s, entry.getKey(), entry.getValue());
            }
        }

        // 2. Substitui variáveis do GerenciadorVariaveis ordenadas da maior para a menor
        List<Map.Entry<String, String>> entradas = new ArrayList<>(gv.getMapaSolidityParaSML().entrySet());
        entradas.sort((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()));

        for (Map.Entry<String, String> entry : entradas) {
            String solVar = entry.getKey();
            String smlVar = entry.getValue();
            if (solVar.startsWith("__")) continue;
            if (solVar.contains("[")) {
                // Expressões indexadas (ex.: pedidosParaCozinha[uint8(c)][uint8(p)]) têm colchetes no fim
                s = s.replace(solVar, smlVar);
            } else {
                s = substituirRespeitandoFronteiras(s, solVar, smlVar);
            }
        }

        // Converte negação booleana `!X` para `not (X)`
        s = s.replaceAll("!\\s*([A-Za-z0-9_]+)", "not ($1)");
        return s.trim();
    }

    private String resolverOperandoParaSML(
            String operando,
            String tipoPadraoSML,
            GerenciadorVariaveis gv,
            Map<String, String> expressoesLocais,
            ListasInfo info) {

        String limpo = operando.trim();
        if (expressoesLocais != null && expressoesLocais.containsKey(limpo)) {
            return expressoesLocais.get(limpo);
        }
        if (gv.buscarVariavelSML(limpo) != null) {
            return gv.buscarVariavelSML(limpo);
        }
        if (limpo.matches("\\d+") || limpo.equals("true") || limpo.equals("false")) {
            return limpo;
        }
        if (limpo.equals("address(0)")) {
            return "\"0x0\"";
        }
        if (limpo.contains(".")) {
            String[] partes = limpo.split("\\.");
            if (partes.length == 2 && !limpo.startsWith("msg.")) {
                for (EnumSolidity en : info.getEnums()) {
                    if (en.getNome().equals(partes[0])) {
                        return partes[1];
                    }
                }
            }
        }
        return gv.obterOuAlocarVariavel(limpo, tipoPadraoSML);
    }

    private boolean ehVariavelIndexada(VariavelGlobal var) {
        return var.getTipoIndice() != null && !var.getTipoIndice().trim().isEmpty();
    }

    private String obterColorSetVariavel(VariavelGlobal var) {
        String tipoBase = mapearTipoPrimitivoSML(var.getTipo());
        if (ehArrayDinamicoLista(var)) {
            return tipoBase + "_LIST";
        }
        if (var.isMapeamento2D()) {
            String t1 = mapearTipoPrimitivoSML(var.getTipoIndice());
            String t2 = mapearTipoPrimitivoSML(var.getTipoIndice2());
            return t1 + "x" + t2 + "x" + tipoBase;
        }
        if (ehVariavelIndexada(var)) {
            String tipoIndice = mapearTipoPrimitivoSML(var.getTipoIndice());
            return tipoIndice + "x" + tipoBase;
        }
        return tipoBase;
    }

    private String obterColorSetParametros(Map<String, String> parametros) {
        List<String> tipos = new ArrayList<>();
        for (String t : parametros.values()) {
            tipos.add(mapearTipoPrimitivoSML(t));
        }
        return String.join("x", tipos);
    }

    public static String mapearTipoPrimitivoSML(String tipoSolidity) {
        if (tipoSolidity == null)
            return "UINT";
        String t = tipoSolidity.trim().toLowerCase();
        if (t.contains("[")) {
            t = t.substring(0, t.indexOf('[')).trim();
        }
        if (t.startsWith("uint") || t.startsWith("int"))
            return "UINT";
        if (t.startsWith("address"))
            return "ADDRESS";
        if (t.equals("bool"))
            return "BOOL";
        if (t.equals("string") || t.startsWith("bytes"))
            return "STRING";
        return t.toUpperCase();
    }

    private String obterValorPadraoPrimitivo(String tipoSolidity, ListasInfo info) {
        String t = tipoSolidity.trim();
        if (t.contains("[")) {
            t = t.substring(0, t.indexOf('[')).trim();
        }
        if (t.startsWith("uint") || t.startsWith("int"))
            return "0";
        if (t.equals("bool"))
            return "false";
        if (t.startsWith("address"))
            return "\"0x0\"";
        if (t.equals("string") || t.startsWith("bytes"))
            return "\"\"";
        for (EnumSolidity en : info.getEnums()) {
            if (en.getNome().equals(t) && !en.getValores().isEmpty()) {
                return en.getValores().get(0);
            }
        }
        return "0";
    }

    private String formatarLiteralSML(String valor, String tipo, ListasInfo info) {
        String v = valor.trim();
        if (v.contains(".")) {
            String[] partes = v.split("\\.");
            if (partes.length == 2)
                return partes[1];
        }
        if (tipo.startsWith("address") && !v.startsWith("\"")) {
            return "\"" + v + "\"";
        }
        return v;
    }

    private boolean funcaoUsaMsgSender(String nomeFuncao, ListasInfo info) {
        for (OperacaoSolidity op : info.getOperacoes()) {
            if (op.getNomeFuncao().equals(nomeFuncao)) {
                if (op.getVariavelDestino().contains("msg.sender")
                        || op.getOperador().contains("msg.sender")
                        || op.getOperandos().toString().contains("msg.sender")) {
                    return true;
                }
            }
        }
        for (Condicional cond : info.getCondicionais()) {
            if (cond.getNomeFuncao().equals(nomeFuncao) && cond.getExpressao().contains("msg.sender")) {
                return true;
            }
        }
        return false;
    }

    private boolean funcaoUsaMsgValue(String nomeFuncao, ListasInfo info) {
        for (OperacaoSolidity op : info.getOperacoes()) {
            if (op.getNomeFuncao().equals(nomeFuncao)) {
                if (op.getVariavelDestino().contains("msg.value")
                        || op.getOperador().contains("msg.value")
                        || op.getOperandos().toString().contains("msg.value")) {
                    return true;
                }
            }
        }
        for (Condicional cond : info.getCondicionais()) {
            if (cond.getNomeFuncao().equals(nomeFuncao) && cond.getExpressao().contains("msg.value")) {
                return true;
            }
        }
        return false;
    }

    private boolean variavelUsadaNaFuncao(String nomeVar, String nomeFuncao, ListasInfo info) {
        for (OperacaoSolidity op : info.getOperacoes()) {
            if (op.getNomeFuncao().equals(nomeFuncao)) {
                if (pertenceAVariavel(op.getVariavelDestino(), nomeVar))
                    return true;
                for (String oper : op.getOperandos()) {
                    if (pertenceAVariavel(oper, nomeVar))
                        return true;
                }
            }
        }
        for (Condicional cond : info.getCondicionais()) {
            if (cond.getNomeFuncao().equals(nomeFuncao) && cond.getExpressao().contains(nomeVar)) {
                return true;
            }
        }
        return false;
    }

    private boolean pertenceAVariavel(String expressao, String nomeVar) {
        String e = expressao.trim();
        if (e.equals(nomeVar) || e.startsWith(nomeVar + "[") || e.startsWith(nomeVar + "."))
            return true;
        for (String tk : tokenizarExpressaoMatematica(e)) {
            if (tk.equals(nomeVar) || tk.startsWith(nomeVar + "[") || tk.startsWith(nomeVar + ".")) {
                return true;
            }
        }
        return false;
    }

    private OperacaoSolidity buscarOperacaoVariavelNaFuncao(
            String nomeFuncao, String nomeVar, ListasInfo info) {
        List<OperacaoSolidity> todas = buscarTodasOperacoesVariavelNaFuncao(nomeFuncao, nomeVar, info);
        return todas.isEmpty() ? null : todas.get(0);
    }

    private List<OperacaoSolidity> buscarTodasOperacoesVariavelNaFuncao(
            String nomeFuncao, String nomeVar, ListasInfo info) {
        List<OperacaoSolidity> lista = new ArrayList<>();
        for (OperacaoSolidity op : info.getOperacoes()) {
            if (op.getNomeFuncao().equals(nomeFuncao)) {
                String dest = op.getVariavelDestino().trim();
                if (dest.equals(nomeVar) || dest.startsWith(nomeVar + "[")) {
                    lista.add(op);
                }
            }
        }
        return lista;
    }

    private String descobrirExpressaoIndiceUsada(String nomeVar, String nomeFuncao, ListasInfo info) {
        String padrao = nomeVar + "[";
        for (OperacaoSolidity op : info.getOperacoes()) {
            if (op.getNomeFuncao().equals(nomeFuncao)) {
                if (op.getVariavelDestino().contains(padrao)) {
                    int idx = op.getVariavelDestino().indexOf(padrao);
                    return extrairIndiceAcesso(op.getVariavelDestino().substring(idx));
                }
                for (String oper : op.getOperandos()) {
                    if (oper.contains(padrao)) {
                        int idx = oper.indexOf(padrao);
                        return extrairIndiceAcesso(oper.substring(idx));
                    }
                }
            }
        }
        for (Condicional cond : info.getCondicionais()) {
            if (cond.getNomeFuncao().equals(nomeFuncao) && cond.getExpressao().contains(padrao)) {
                int idx = cond.getExpressao().indexOf(padrao);
                return extrairIndiceAcesso(cond.getExpressao().substring(idx));
            }
        }
        return "msg.sender";
    }

    private String[] descobrirExpressoesIndice2D(String nomeVar, String nomeFuncao, ListasInfo info) {
        String padrao = nomeVar + "[";
        for (OperacaoSolidity op : info.getOperacoes()) {
            if (op.getNomeFuncao().equals(nomeFuncao)) {
                if (op.getVariavelDestino().contains(padrao)) {
                    int idx = op.getVariavelDestino().indexOf(padrao);
                    String[] res = extrairIndicesAcesso2D(op.getVariavelDestino().substring(idx));
                    if (res != null) return res;
                }
                for (String oper : op.getOperandos()) {
                    if (oper.contains(padrao)) {
                        int idx = oper.indexOf(padrao);
                        String[] res = extrairIndicesAcesso2D(oper.substring(idx));
                        if (res != null) return res;
                    }
                }
            }
        }
        for (Condicional cond : info.getCondicionais()) {
            if (cond.getNomeFuncao().equals(nomeFuncao) && cond.getExpressao().contains(padrao)) {
                int idx = cond.getExpressao().indexOf(padrao);
                String[] res = extrairIndicesAcesso2D(cond.getExpressao().substring(idx));
                if (res != null) return res;
            }
        }
        return new String[] { "0", "0" };
    }

    private String extrairIndiceAcesso(String exprComColchetes) {
        int abre = exprComColchetes.indexOf('[');
        int fecha = exprComColchetes.indexOf(']', abre);
        if (abre != -1 && fecha != -1) {
            return exprComColchetes.substring(abre + 1, fecha).trim();
        }
        return exprComColchetes;
    }

    private String[] extrairIndicesAcesso2D(String exprComColchetes) {
        int abre1 = exprComColchetes.indexOf('[');
        if (abre1 == -1) return null;
        int fecha1 = exprComColchetes.indexOf(']', abre1);
        if (fecha1 == -1) return null;
        int abre2 = exprComColchetes.indexOf('[', fecha1 + 1);
        if (abre2 == -1) return null;
        int fecha2 = exprComColchetes.indexOf(']', abre2);
        if (fecha2 == -1) return null;
        return new String[] {
                exprComColchetes.substring(abre1 + 1, fecha1).trim(),
                exprComColchetes.substring(abre2 + 1, fecha2).trim()
        };
    }

    private List<Condicional> buscarCondicionaisDaFuncao(String nomeFuncao, ListasInfo info) {
        List<Condicional> lista = new ArrayList<>();
        for (Condicional c : info.getCondicionais()) {
            if (c.getNomeFuncao().equals(nomeFuncao)) {
                lista.add(c);
            }
        }
        return lista;
    }

    public List<Lugar> getLugares() {
        return lugares;
    }

    public List<Transicao> getTransicoes() {
        return transicoes;
    }

    public List<Arco> getArcos() {
        return arcos;
    }

    public Map<String, GerenciadorVariaveis> getGerenciadoresLocais() {
        return gerenciadoresLocais;
    }

    public Map<String, String> getVariavelListaPorVar() {
        return variavelListaPorVar;
    }

    public Map<String, String> getTipoListaPorVar() {
        return tipoListaPorVar;
    }

    public void exibirResultados() {
        Map<String, String> nomesElementos = new HashMap<>();
        for (Lugar l : this.lugares) {
            nomesElementos.put(l.getId(), l.getName());
        }
        for (Transicao t : this.transicoes) {
            nomesElementos.put(t.getId(), t.getName());
        }

        System.out.println("==========================================================");
        System.out.println("         RESULTADO DA TRANSFORMACAO (RPC GERADA)          ");
        System.out.println("==========================================================");

        System.out.println("\n--- LUGARES (P) [" + this.lugares.size() + "] ---");
        for (Lugar l : this.lugares) {
            String marcacao = (l.getInitialMarking() == null || l.getInitialMarking().isEmpty())
                    ? "vazio"
                    : l.getInitialMarking();
            String tipoLugar = l.isOracle() ? " [ORACULO]" : "";
            System.out.printf("  %-4s | Nome: %-20s | Cor: %-24s | Init: %-10s%s%n",
                    l.getId(), l.getName(), l.getColorSet(), marcacao, tipoLugar);
        }

        System.out.println("\n--- TRANSICOES (T) [" + this.transicoes.size() + "] ---");
        for (Transicao t : this.transicoes) {
            String guarda = (t.getGuard() == null || t.getGuard().isEmpty())
                    ? "true"
                    : t.getGuard();
            System.out.printf("  %-4s | Nome: %-22s | Guarda: %s%n",
                    t.getId(), t.getName(), guarda);
        }

        System.out.println("\n--- ARCOS (A) [" + this.arcos.size() + "] ---");
        for (Arco a : this.arcos) {
            String nomeOrigem = nomesElementos.getOrDefault(a.getSourceId(), a.getSourceId());
            String nomeDestino = nomesElementos.getOrDefault(a.getTargetId(), a.getTargetId());
            String origemFormatada = a.getSourceId() + " (" + nomeOrigem + ")";
            String destinoFormatada = a.getTargetId() + " (" + nomeDestino + ")";

            System.out.printf("  %-4s | %-26s ---> %-26s | Expr: %s%n",
                    a.getId(), origemFormatada, destinoFormatada, a.getExpression());
        }

        if (this.variavelListaPorVar != null && !this.variavelListaPorVar.isEmpty()) {
            System.out.println("\n--- MAPEAMENTO DO LUGAR CONSOLIDADO (chaves_init) ---");
            for (Map.Entry<String, String> entry : this.variavelListaPorVar.entrySet()) {
                String nomeVar = entry.getKey();
                String varLista = entry.getValue();
                String tipoLista = this.tipoListaPorVar.get(nomeVar);
                System.out.printf("  Variavel Indexada: %-15s -> Lista SML: %-4s (%s)%n",
                        nomeVar, varLista, tipoLista);
            }
        }
        System.out.println("==========================================================\n");
    }

    public void mostrarResultado() {
        exibirResultados();
    }
}
