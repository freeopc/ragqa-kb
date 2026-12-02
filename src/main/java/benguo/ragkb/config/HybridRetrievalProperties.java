package benguo.ragkb.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 混合检索配置：向量召回 + 关键词全文召回，经 RRF（Reciprocal Rank Fusion）融合后再进入重排。
 *
 * <p>纯向量召回对编号、型号、专有名词等「字面匹配」不敏感，补一路关键词召回可明显提升命中率；
 * RRF 只看名次不看分数尺度，因此不需要把余弦相似度与全文相关度做归一化对齐。</p>
 */
@ConfigurationProperties(prefix = "rag.hybrid")
public class HybridRetrievalProperties {

    /** 混合检索总开关；关闭时退化为原来的纯向量召回 */
    private boolean enabled = true;

    /** 向量召回候选数（融合前的池子） */
    private int vectorTopK = 20;

    /** 向量召回相似度阈值，0 表示不过滤 */
    private double vectorThreshold = 0.0;

    /** 关键词召回候选数（融合前的池子） */
    private int keywordTopK = 20;

    /** 融合后送入重排器的候选数 */
    private int fuseTopK = 15;

    /** RRF 平滑常数，越大越弱化 top1 优势 */
    private int rrfK = 60;

    /**
     * RRF 中向量名次的权重。两路默认等权（标准 RRF）：
     * 向量召回即使全是无关文档也会占满候选池，权重更高时会把关键词召回的
     * 前几名整池挤掉（例如查询「Milano」时只剩向量捞出的资治通鉴片段）。
     */
    private double vectorWeight = 1.0;

    /** RRF 中关键词名次的权重（默认与向量等权，精排由重排器统一决定） */
    private double keywordWeight = 1.0;

    /** 命中块的相邻上下文扩展开关（重排后执行） */
    private boolean expandEnabled = true;

    /** 相邻扩展的半径（1 表示取前一块/后一块） */
    private int expandRadius = 1;

    /** 最多对前 N 个命中块做相邻扩展，避免上下文膨胀 */
    private int expandMaxDocs = 3;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getVectorTopK() {
        return vectorTopK;
    }

    public void setVectorTopK(int vectorTopK) {
        this.vectorTopK = vectorTopK;
    }

    public double getVectorThreshold() {
        return vectorThreshold;
    }

    public void setVectorThreshold(double vectorThreshold) {
        this.vectorThreshold = vectorThreshold;
    }

    public int getKeywordTopK() {
        return keywordTopK;
    }

    public void setKeywordTopK(int keywordTopK) {
        this.keywordTopK = keywordTopK;
    }

    public int getFuseTopK() {
        return fuseTopK;
    }

    public void setFuseTopK(int fuseTopK) {
        this.fuseTopK = fuseTopK;
    }

    public int getRrfK() {
        return rrfK;
    }

    public void setRrfK(int rrfK) {
        this.rrfK = rrfK;
    }

    public double getVectorWeight() {
        return vectorWeight;
    }

    public void setVectorWeight(double vectorWeight) {
        this.vectorWeight = vectorWeight;
    }

    public double getKeywordWeight() {
        return keywordWeight;
    }

    public void setKeywordWeight(double keywordWeight) {
        this.keywordWeight = keywordWeight;
    }

    public boolean isExpandEnabled() {
        return expandEnabled;
    }

    public void setExpandEnabled(boolean expandEnabled) {
        this.expandEnabled = expandEnabled;
    }

    public int getExpandRadius() {
        return expandRadius;
    }

    public void setExpandRadius(int expandRadius) {
        this.expandRadius = expandRadius;
    }

    public int getExpandMaxDocs() {
        return expandMaxDocs;
    }

    public void setExpandMaxDocs(int expandMaxDocs) {
        this.expandMaxDocs = expandMaxDocs;
    }
}
