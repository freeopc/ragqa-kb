/**
 * 轻量 Markdown 渲染器（无第三方依赖）。
 *
 * 问答回答是模型输出的 Markdown 文本（**加粗**、`代码`、```代码块```、列表、表格等），
 * 直接以纯文本展示会把 `**` 这类标记原样露出来。这里把常见 Markdown 子集转成 HTML。
 *
 * 安全约定：输入先整体 HTML 转义，再在转义后的文本上做标记替换，因此无法注入原始 HTML；
 * 仅 [文本](链接) 会生成 <a>，且链接协议做白名单校验。
 */

const escapeHtml = (s) => s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')

/** 链接协议白名单：http/https/mailto/锚点/相对路径 */
const isSafeUrl = (url) => /^(https?:|mailto:|\/|#|\.)/i.test(url)

const PLACEHOLDER = (i) => `\u0000${i}\u0000`

/**
 * 行内标记：`代码`、[文本](链接)、**加粗**、*斜体*、~~删除线~~。
 * 行内代码先抽成占位符，避免其中的下划线/星号被当成标记。
 */
function renderInline(raw) {
    let text = escapeHtml(raw)
    const codes = []

    text = text.replace(/`([^`\n]+)`/g, (_, code) => {
        codes.push(`<code>${code}</code>`)
        return PLACEHOLDER(codes.length - 1)
    })

    // [文本](链接)
    text = text.replace(/\[([^\]\n]+)\]\(([^)\s]+)(?:\s+&quot;[^&]*&quot;)?\)/g, (_, label, url) =>
        isSafeUrl(url)
            ? `<a href="${url}" target="_blank" rel="noopener noreferrer">${label}</a>`
            : label)

    // **加粗** / __加粗__
    text = text.replace(/\*\*([^*\n]+?)\*\*/g, '<strong>$1</strong>')
    text = text.replace(/__([^_\n]+?)__/g, '<strong>$1</strong>')
    // ~~删除线~~
    text = text.replace(/~~([^~\n]+?)~~/g, '<del>$1</del>')
    // *斜体* / _斜体_（边界用非单词字符，兼容中文标点；避开已生成的 strong 标签内部）
    text = text.replace(/(^|[^\w*])_(?!_)([^_\n]+?)_(?=$|[^\w*])/g, '$1<em>$2</em>')
    text = text.replace(/(^|[^\w*])\*(?!\*)([^*\n]+?)\*(?=$|[^\w*])/g, '$1<em>$2</em>')

    return text.replace(/\u0000(\d+)\u0000/g, (_, i) => codes[Number(i)] || '')
}

/** 表格分隔行：| --- | :---: | ---: | */
const TABLE_SEPARATOR = /^\s*\|?[\s:|-]+\|[\s:|-]*$/
const TABLE_ROW = /\|.*\|/
const HEADING = /^(#{1,6})\s+(.*)$/
const BLOCKQUOTE = /^\s*>\s?(.*)$/
const UL_ITEM = /^\s*[-*+]\s+(.*)$/
const OL_ITEM = /^\s*\d+\.\s+(.*)$/
const HR = /^\s*([-*_])\1{2,}\s*$/

/** 按 | 切分表格行，去掉首尾空单元 */
function splitCells(line) {
    let s = line.trim()
    if (s.startsWith('|')) s = s.slice(1)
    if (s.endsWith('|')) s = s.slice(0, -1)
    return s.split('|').map((c) => c.trim())
}

/**
 * 把 Markdown 文本渲染成 HTML 字符串。
 *
 * @param {string} input 模型输出的原始文本
 * @returns {string} 可直接用于 v-html 的安全 HTML
 */
export function renderMarkdown(input) {
    if (!input) return ''
    let text = String(input).replace(/\r\n?/g, '\n')

    // 流式输出时代码块可能还没闭合：补一个结束标记，避免整段被当成代码吞掉
    const fenceCount = (text.match(/^\s*```/gm) || []).length
    if (fenceCount % 2 === 1) {
        text += '\n```'
    }

    const lines = text.split('\n')
    const out = []
    let paragraph = []
    let i = 0

    const flushParagraph = () => {
        if (!paragraph.length) return
        out.push(`<p>${paragraph.map(renderInline).join('<br>')}</p>`)
        paragraph = []
    }

    while (i < lines.length) {
        const line = lines[i]

        // 代码块
        const fence = line.match(/^\s*```\s*([^\s`]*)\s*$/)
        if (fence) {
            flushParagraph()
            const lang = fence[1]
            const body = []
            i++
            while (i < lines.length && !/^\s*```\s*$/.test(lines[i])) {
                body.push(lines[i])
                i++
            }
            i++ // 跳过结束的 ```
            const cls = lang ? ` class="lang-${escapeHtml(lang)}"` : ''
            out.push(`<pre><code${cls}>${escapeHtml(body.join('\n'))}</code></pre>`)
            continue
        }

        // 表格：当前行含 |，下一行是分隔行
        if (TABLE_ROW.test(line) && i + 1 < lines.length && TABLE_SEPARATOR.test(lines[i + 1])) {
            flushParagraph()
            const header = splitCells(line)
            const rows = []
            i += 2
            while (i < lines.length && TABLE_ROW.test(lines[i])) {
                rows.push(splitCells(lines[i]))
                i++
            }
            const head = header.map((c) => `<th>${renderInline(c)}</th>`).join('')
            const body = rows.map((cells) => {
                const padded = header.map((_, idx) => cells[idx] || '')
                return `<tr>${padded.map((c) => `<td>${renderInline(c)}</td>`).join('')}</tr>`
            }).join('')
            out.push(`<table><thead><tr>${head}</tr></thead><tbody>${body}</tbody></table>`)
            continue
        }

        // 标题
        const heading = line.match(HEADING)
        if (heading) {
            flushParagraph()
            const level = Math.min(heading[1].length + 1, 6)
            out.push(`<h${level}>${renderInline(heading[2])}</h${level}>`)
            i++
            continue
        }

        // 分割线
        if (HR.test(line)) {
            flushParagraph()
            out.push('<hr>')
            i++
            continue
        }

        // 引用块
        if (BLOCKQUOTE.test(line)) {
            flushParagraph()
            const body = []
            while (i < lines.length && BLOCKQUOTE.test(lines[i])) {
                body.push(lines[i].match(BLOCKQUOTE)[1])
                i++
            }
            out.push(`<blockquote>${renderInline(body.join('\n'))}</blockquote>`)
            continue
        }

        // 列表（无序/有序，按连续同类行成组）
        if (UL_ITEM.test(line) || OL_ITEM.test(line)) {
            flushParagraph()
            const ordered = OL_ITEM.test(line)
            const pattern = ordered ? OL_ITEM : UL_ITEM
            const items = []
            while (i < lines.length && pattern.test(lines[i])) {
                items.push(lines[i].match(pattern)[1])
                i++
            }
            const tag = ordered ? 'ol' : 'ul'
            out.push(`<${tag}>${items.map((t) => `<li>${renderInline(t)}</li>`).join('')}</${tag}>`)
            continue
        }

        // 空行：结束当前段落
        if (!line.trim()) {
            flushParagraph()
            i++
            continue
        }

        paragraph.push(line)
        i++
    }
    flushParagraph()
    return out.join('\n')
}
