package sol_rdp.solidity;

public class VariavelGlobal {
    private String nome;
    private String tipo;
    private String visibilidade;
    private String valorInicial;
    private String tipoIndice;
    private String tipoIndice2;
    private boolean arrayDinamico;

    public VariavelGlobal(String nome, String tipo, String visibilidade, String valorInicial, String tipoIndice) {
        this(nome, tipo, visibilidade, valorInicial, tipoIndice, "", false);
    }

    public VariavelGlobal(String nome, String tipo, String visibilidade, String valorInicial,
            String tipoIndice, String tipoIndice2, boolean arrayDinamico) {
        this.nome = nome;
        this.tipo = tipo;
        this.visibilidade = visibilidade;
        this.valorInicial = valorInicial;
        this.tipoIndice = tipoIndice;
        this.tipoIndice2 = tipoIndice2 != null ? tipoIndice2 : "";
        this.arrayDinamico = arrayDinamico;
    }

    public VariavelGlobal(String nome, String tipo, String visibilidade) {
        this(nome, tipo, visibilidade, "", "", "", false);
    }

    public String getNome() {
        return nome;
    }

    public void setNome(String nome) {
        this.nome = nome;
    }

    public String getTipo() {
        return tipo;
    }

    public void setTipo(String tipo) {
        this.tipo = tipo;
    }

    public String getVisibilidade() {
        return visibilidade;
    }

    public void setVisibilidade(String visibilidade) {
        this.visibilidade = visibilidade;
    }

    public String getValorInicial() {
        return valorInicial;
    }

    public void setValorInicial(String valorInicial) {
        this.valorInicial = valorInicial;
    }

    public String getTipoIndice() {
        return tipoIndice;
    }

    public void setTipoIndice(String tipoIndice) {
        this.tipoIndice = tipoIndice;
    }

    public String getTipoIndice2() {
        return tipoIndice2;
    }

    public void setTipoIndice2(String tipoIndice2) {
        this.tipoIndice2 = tipoIndice2 != null ? tipoIndice2 : "";
    }

    public boolean isArrayDinamico() {
        return arrayDinamico;
    }

    public void setArrayDinamico(boolean arrayDinamico) {
        this.arrayDinamico = arrayDinamico;
    }

    public boolean isMapeamento2D() {
        return tipoIndice != null && !tipoIndice.trim().isEmpty()
                && tipoIndice2 != null && !tipoIndice2.trim().isEmpty();
    }

    @Override
    public String toString() {
        return String.format("VariavelGlobal{nome='%s', tipo='%s', visibilidade='%s', valorInicial='%s', tipoIndice='%s'}",
                nome, tipo, visibilidade, valorInicial, tipoIndice);
    }
}
