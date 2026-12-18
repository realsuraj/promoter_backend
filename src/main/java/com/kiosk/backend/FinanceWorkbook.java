package com.kiosk.backend;

import javax.xml.stream.*;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

final class FinanceWorkbook {
  private record Sheet(String name, String relationship) {}

  private FinanceWorkbook() {}

  static void read(Path file, FinanceFile.RowSink sink) throws IOException {
    var factory = XMLInputFactory.newFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    try (var zip = new ZipFile(file.toFile())) {
      long expanded = 0;
      if (zip.size() > 10000) throw new FinanceFile.Invalid("The workbook contains too many ZIP entries.");
      for (var files = zip.entries(); files.hasMoreElements();) {
        long size = files.nextElement().getSize();
        if (size < 0 || size > (8L << 30) - expanded) throw new FinanceFile.Invalid("The workbook expands beyond 8 GiB. Split it into smaller files.");
        expanded += size;
      }
      var sheets = new ArrayList<Sheet>();
      boolean date1904 = false;
      try (var part = new Part(zip, factory, "xl/workbook.xml")) {
        var xml = part.xml;
        while (xml.hasNext()) {
          if (xml.next() != XMLStreamConstants.START_ELEMENT) continue;
          if (xml.getLocalName().equals("sheet")) {
            String relationship = null;
            for (int i = 0; i < xml.getAttributeCount(); i++) {
              if (xml.getAttributeLocalName(i).equals("id")) relationship = xml.getAttributeValue(i);
            }
            sheets.add(new Sheet(attribute(xml, "name"), relationship));
          } else if (xml.getLocalName().equals("workbookPr")) {
            date1904 = List.of("true", "1").contains(Objects.toString(attribute(xml, "date1904"), ""));
          }
        }
      }
      var targets = new HashMap<String, String>();
      String sharedStrings = null;
      try (var part = new Part(zip, factory, "xl/_rels/workbook.xml.rels")) {
        var xml = part.xml;
        while (xml.hasNext()) {
          if (xml.next() != XMLStreamConstants.START_ELEMENT || !xml.getLocalName().equals("Relationship")) continue;
          String type = Objects.toString(attribute(xml, "Type"), "");
          if (!type.endsWith("/worksheet") && !type.endsWith("/sharedStrings")) continue;
          if ("External".equals(attribute(xml, "TargetMode"))) throw new FinanceFile.Invalid("External workbook data is unsupported.");
          String target = URI.create("/xl/workbook.xml").resolve(attribute(xml, "Target")).normalize().getPath();
          if (target == null || target.length() < 2 || !target.startsWith("/")) throw new FinanceFile.Invalid("Invalid workbook part.");
          if (type.endsWith("/worksheet")) targets.put(attribute(xml, "Id"), target.substring(1));
          else sharedStrings = target.substring(1);
        }
      }
      Path scratch = file.resolveSibling(file.getFileName() + ".scratch");
      Files.createDirectories(scratch);
      try {
        if (sharedStrings != null) indexStrings(zip, factory, sharedStrings, scratch);
        int worksheets = 0;
        try (var strings = sharedStrings == null ? null : new Strings(scratch)) {
          for (var sheet : sheets) {
            String target = targets.get(sheet.relationship());
            if (target == null) continue;
            readSheet(zip, factory, target, new FinanceFile.InputRows(sheet.name(), date1904, sink), strings);
            worksheets++;
          }
        }
        if (worksheets == 0) throw new FinanceFile.Invalid("The workbook has no worksheets.");
      } finally {
        Files.deleteIfExists(scratch.resolve("data"));
        Files.deleteIfExists(scratch.resolve("index"));
        Files.deleteIfExists(scratch);
      }
    } catch (XMLStreamException | IllegalArgumentException | ZipException error) {
      throw new FinanceFile.Invalid("Invalid XLSX workbook. Save it as a standard .xlsx file and retry.");
    }
  }

  private static void readSheet(ZipFile zip, XMLInputFactory factory, String name,
                                FinanceFile.InputRows rows, Strings strings) throws IOException, XMLStreamException {
    try (var part = new Part(zip, factory, name)) {
      var xml = part.xml;
      var values = new ArrayList<String>();
      var numeric = new BitSet();
      long row = 0;
      int nextColumn = 0;
      int rowLength = 0;
      boolean inRow = false;
      while (xml.hasNext()) {
        int event = xml.next();
        if (event == XMLStreamConstants.START_ELEMENT) {
          if (xml.getLocalName().equals("row")) {
            row = Long.parseLong(Objects.toString(attribute(xml, "r"), Long.toString(row + 1)));
            values.clear();
            numeric.clear();
            nextColumn = 0;
            rowLength = 0;
            inRow = true;
          } else if (inRow && xml.getLocalName().equals("c")) {
            String reference = attribute(xml, "r");
            int col = reference == null ? nextColumn : columnNumber(reference);
            if (col < nextColumn || col >= 16384) throw new FinanceFile.Invalid("Invalid cell reference in worksheet row " + row + ".");
            String type = Objects.toString(attribute(xml, "t"), "n");
            String value = cellText(xml, "c", "v", "t", reference);
            if ("s".equals(type) && !value.isEmpty()) {
              if (strings == null) throw new FinanceFile.Invalid("The workbook is missing its shared strings.");
              value = strings.get(Integer.parseInt(value));
            }
            if ("e".equals(type) && !value.isEmpty()) throw new FinanceFile.Invalid("Excel cell " + reference + " contains an error.");
            if ("n".equals(type) && !value.isEmpty()) numeric.set(col);
            rowLength += value.length();
            if (rowLength > 1_048_576) throw new FinanceFile.Invalid("Worksheet row " + row + " is too large.");
            while (values.size() < col) values.add(null);
            values.add(value);
            nextColumn = col + 1;
          }
        } else if (event == XMLStreamConstants.END_ELEMENT && xml.getLocalName().equals("row") && inRow) {
          rows.accept(values, row, numeric);
          inRow = false;
        }
      }
    }
  }

  private static int columnNumber(String reference) {
    int column = 0;
    for (int i = 0; i < reference.length(); i++) {
      char letter = reference.charAt(i);
      if (letter < 'A' || letter > 'Z') break;
      column = column * 26 + letter - 'A' + 1;
      if (column > 16384) return -1;
    }
    return column - 1;
  }

  private static void indexStrings(ZipFile zip, XMLInputFactory factory, String name, Path scratch)
      throws IOException, XMLStreamException {
    try (var part = new Part(zip, factory, name);
         var index = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(scratch.resolve("index"))));
         var data = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(scratch.resolve("data"))))) {
      long offset = 0;
      var xml = part.xml;
      while (xml.hasNext()) {
        if (xml.next() != XMLStreamConstants.START_ELEMENT || !xml.getLocalName().equals("si")) continue;
        byte[] value = cellText(xml, "si", "t", "t", null).getBytes(StandardCharsets.UTF_8);
        index.writeLong(offset);
        data.writeInt(value.length);
        data.write(value);
        offset += Integer.BYTES + value.length;
      }
    }
  }

  private static String cellText(XMLStreamReader xml, String end, String first, String second, String reference)
      throws XMLStreamException, FinanceFile.Invalid {
    var value = new StringBuilder();
    boolean reading = false;
    boolean phonetic = false;
    boolean formula = false;
    while (xml.hasNext()) {
      int event = xml.next();
      if (event == XMLStreamConstants.START_ELEMENT) {
        String name = xml.getLocalName();
        if (name.equals("rPh")) phonetic = true;
        if (name.equals("f")) formula = true;
        if (!phonetic && (name.equals(first) || name.equals(second))) reading = true;
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        String name = xml.getLocalName();
        if (name.equals(end)) {
          if (formula && value.isEmpty() && "c".equals(end)) {
            throw new FinanceFile.Invalid("Excel cell " + reference + " has a formula with no saved result. Recalculate and save the workbook.");
          }
          return value.toString();
        }
        if (name.equals("rPh")) phonetic = false;
        if (name.equals(first) || name.equals(second)) reading = false;
      } else if (reading && (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA
          || event == XMLStreamConstants.SPACE)) {
        if (value.length() + xml.getTextLength() > 32767) throw new FinanceFile.Invalid("An Excel cell exceeds 32,767 characters.");
        value.append(xml.getTextCharacters(), xml.getTextStart(), xml.getTextLength());
      }
    }
    throw new FinanceFile.Invalid("Incomplete worksheet cell.");
  }

  private static String attribute(XMLStreamReader xml, String name) {
    return xml.getAttributeValue(null, name);
  }

  private static final class Part implements AutoCloseable {
    final InputStream input;
    final XMLStreamReader xml;

    Part(ZipFile zip, XMLInputFactory factory, String name) throws IOException, XMLStreamException {
      var entry = zip.getEntry(name);
      if (entry == null) throw new FinanceFile.Invalid("Missing workbook part " + name + ".");
      input = zip.getInputStream(entry);
      try {
        xml = factory.createXMLStreamReader(input);
      } catch (XMLStreamException error) {
        input.close();
        throw error;
      }
    }

    @Override public void close() throws IOException, XMLStreamException {
      try (input) { xml.close(); }
    }
  }

  private static final class Strings implements AutoCloseable {
    private final RandomAccessFile index;
    private final RandomAccessFile data;
    private final long count;
    private final LinkedHashMap<Integer, String> cache = new LinkedHashMap<>(1024, 0.75f, true) {
      @Override protected boolean removeEldestEntry(Map.Entry<Integer, String> eldest) { return size() > 1024; }
    };

    Strings(Path scratch) throws IOException {
      index = new RandomAccessFile(scratch.resolve("index").toFile(), "r");
      try {
        count = index.length() / Long.BYTES;
        data = new RandomAccessFile(scratch.resolve("data").toFile(), "r");
      } catch (IOException error) {
        index.close();
        throw error;
      }
    }

    String get(int id) throws IOException {
      if (id < 0 || id >= count) throw new FinanceFile.Invalid("Invalid workbook shared string reference.");
      String cached = cache.get(id);
      if (cached != null) return cached;
      index.seek((long) id * Long.BYTES);
      data.seek(index.readLong());
      byte[] bytes = new byte[data.readInt()];
      data.readFully(bytes);
      String value = new String(bytes, StandardCharsets.UTF_8);
      if (value.length() <= 512) cache.put(id, value);
      return value;
    }

    @Override public void close() throws IOException {
      try (index; data) {}
    }
  }
}
