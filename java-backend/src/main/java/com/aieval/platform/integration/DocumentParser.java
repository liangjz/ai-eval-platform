package com.aieval.platform.integration;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.imageio.ImageIO;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.TextCleaner;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * Parses uploaded knowledge-base documents into plain text.
 */
public final class DocumentParser {

    private static final Logger LOGGER = LoggerFactory.getLogger(DocumentParser.class);

    private static final Set<String> TEXT_SUFFIXES = Set.of(".txt", ".md", ".markdown", ".csv", ".json");
    private static final Charset GBK = Charset.forName("GBK");
    private static final float OCR_DPI = 300.0f;
    private static final String OCR_LANGUAGE = "chi_sim+eng";
    private static final int OCR_TIMEOUT_SECONDS = 300;
    private static final int TESSERACT_PROBE_TIMEOUT_SECONDS = 10;
    private static final int UTF8_BOM_CODE_POINT = 0xFEFF;

    private DocumentParser() {
    }

    public static String parseUploadedFile(String filename, byte[] content) {
        String suffix = suffixOf(filename);
        if (TEXT_SUFFIXES.contains(suffix)) {
            return decodeText(content);
        }
        if (".docx".equals(suffix)) {
            return parseDocx(content);
        }
        if (".pdf".equals(suffix)) {
            return parsePdf(content);
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "暂不支持的文件类型: " + (suffix.isEmpty() ? "unknown" : suffix));
    }

    private static String suffixOf(String filename) {
        if (filename == null || filename.isBlank()) {
            return "";
        }
        String name = filename.strip();
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String decodeText(byte[] content) {
        String utf8 = decodeStrict(content, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return stripBom(utf8);
        }
        String gbk = decodeStrict(content, GBK);
        if (gbk != null) {
            return stripBom(gbk);
        }
        return stripBom(new String(content, StandardCharsets.UTF_8));
    }

    private static String decodeStrict(byte[] content, Charset charset) {
        try {
            return charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content))
                    .toString();
        } catch (CharacterCodingException exception) {
            return null;
        }
    }

    private static String stripBom(String text) {
        return text != null && !text.isEmpty() && text.charAt(0) == UTF8_BOM_CODE_POINT
                ? text.substring(1)
                : text;
    }

    private static String parseDocx(byte[] content) {
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(content))) {
            return document.getParagraphs().stream()
                    .map(paragraph -> paragraph.getText())
                    .filter(text -> text != null && !text.isBlank())
                    .collect(Collectors.joining("\n"));
        } catch (IOException exception) {
            LOGGER.error("无法读取 .docx 文件", exception);
            throw new ApiException(HttpStatus.BAD_REQUEST, "无法读取 .docx 文件: " + exception.getMessage());
        }
    }

    private static String parsePdf(byte[] content) {
        try (PDDocument document = PDDocument.load(content)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            List<String> pageTexts = new ArrayList<>();
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                pageTexts.add(stripper.getText(document));
            }

            String cleaned = TextCleaner.cleanPdfText(pageTexts);
            if (!cleaned.isBlank()) {
                return cleaned;
            }

            String ocrText = ocrPdf(content);
            if (!ocrText.isBlank()) {
                return ocrText;
            }

            return pageTexts.stream()
                    .filter(text -> text != null && !text.isBlank())
                    .collect(Collectors.joining("\n"))
                    .strip();
        } catch (IOException exception) {
            LOGGER.error("无法读取 .pdf 文件", exception);
            throw new ApiException(HttpStatus.BAD_REQUEST, "无法读取 .pdf 文件: " + exception.getMessage());
        }
    }

    private static String ocrPdf(byte[] content) {
        if (!isTesseractAvailable()) {
            LOGGER.debug("未检测到 tesseract，跳过 PDF OCR 兜底");
            return "";
        }
        Path tempDirectory = null;
        try (PDDocument document = PDDocument.load(content)) {
            tempDirectory = Files.createTempDirectory("rag-pdf-ocr-");
            PDFRenderer renderer = new PDFRenderer(document);
            List<String> pageTexts = new ArrayList<>();
            for (int pageIndex = 0; pageIndex < document.getNumberOfPages(); pageIndex++) {
                BufferedImage image = renderer.renderImageWithDPI(pageIndex, OCR_DPI);
                Path imagePath = tempDirectory.resolve("page-" + pageIndex + ".png");
                ImageIO.write(image, "png", imagePath.toFile());
                Path outputBase = tempDirectory.resolve("page-" + pageIndex);
                List<String> command = List.of(
                        "tesseract", imagePath.toString(), outputBase.toString(),
                        "-l", OCR_LANGUAGE, "--psm", "6");
                Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
                if (!process.waitFor(OCR_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    LOGGER.warn("PDF OCR 第 {} 页超时", pageIndex + 1);
                    continue;
                }
                Path textPath = outputBase.resolveSibling(outputBase.getFileName() + ".txt");
                if (process.exitValue() == 0 && Files.exists(textPath)) {
                    pageTexts.add(Files.readString(textPath, StandardCharsets.UTF_8));
                } else {
                    LOGGER.warn("PDF OCR 第 {} 页失败，退出码 {}", pageIndex + 1, process.exitValue());
                }
            }
            return TextCleaner.cleanPdfText(pageTexts);
        } catch (Exception exception) {
            LOGGER.warn("PDF OCR 执行失败，保留文本层结果", exception);
            return "";
        } finally {
            deleteRecursively(tempDirectory);
        }
    }

    private static boolean isTesseractAvailable() {
        try {
            Process process = new ProcessBuilder("tesseract", "--version")
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(TESSERACT_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException exception) {
            LOGGER.debug("未检测到 tesseract 可执行文件", exception);
            return false;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void deleteRecursively(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException exception) {
                    LOGGER.warn("清理 OCR 临时文件失败: {}", path, exception);
                }
            });
        } catch (IOException exception) {
            LOGGER.warn("清理 OCR 临时目录失败: {}", directory, exception);
        }
    }
}
