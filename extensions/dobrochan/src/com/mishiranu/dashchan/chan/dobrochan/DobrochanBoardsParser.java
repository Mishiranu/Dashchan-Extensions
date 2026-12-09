package com.mishiranu.dashchan.chan.dobrochan;

import chan.content.model.Board;
import chan.content.model.BoardCategory;
import chan.text.ParseException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <p>Список досок добросбор отдаёт HTML'ом, JSON'а со списком досок нет.
 * Адрес страницы - {@code frame.xhtml} (тот же, что открывают люди в разделе
 * "Доски" на сайте).</p>
 *
 * <p>Разметку разбираем сами, а не через {@code TemplateParser}: шаблон, который
 * был здесь раньше, искал заголовки категорий в {@code <td class="header">}, а
 * hanabira отдаёт их в {@code <label class="section-header">}. Из-за несовпадения
 * парсер не находил ни одной категории и {@code convert} возвращал пустой список,
 * что Dashchan показывал как "Empty response".</p>
 *
 * <p>Категории больше не отбираются и не переставляются по жёстко прописанному
 * списку названий: берутся все секции, какие нашлись, в порядке страницы. Раньше
 * любая новая категория на добросборе (например "Плеер", которая сейчас стоит
 * первой) просто исчезала из клиента.</p>
 */
public class DobrochanBoardsParser {
	/** <p>Заголовок секции: {@code <label class="section-header" for="section_3">Общее</label>}.</p> */
	private static final Pattern SECTION_HEADER_PATTERN = Pattern.compile(
			"<label[^>]*class=\"section-header\"[^>]*>(.*?)</label>",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

	/**
	 * <p>Ссылка на доску: {@code <a target="board" title="/b/ ..." href="/b/index.xhtml">...</a>}.
	 * Имя доски берётся из адреса, а не из текста: в тексте стоит счётчик тредов.</p>
	 */
	private static final Pattern BOARD_LINK_PATTERN = Pattern.compile(
			"<a\\b[^>]*href=\"/(\\w+)/index\\.xhtml\"[^>]*>(.*?)</a>",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

	/** <p>Счётчик тредов внутри ссылки: {@code <span class="board-count">[12345</span>}.</p> */
	private static final Pattern BOARD_COUNT_PATTERN = Pattern.compile("\\[[\\d ]++\\]");

	/** <p>Комментарии: в них лежит закомментированная старая разметка {@code /b/ — }</p> */
	private static final Pattern HTML_COMMENT_PATTERN = Pattern.compile(
			"<!--.*?-->", Pattern.DOTALL);

	private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]*+>");

	private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s++");

	public ArrayList<BoardCategory> convert(InputStream input) throws IOException, ParseException {
		String html = readFully(input);
		// Порядок обхода важен: нужно понять, к какой секции относится доска,
		// поэтому делаем два прохода и сливаем находки по смещению в тексте.
		// Отрицательный индекс в items - доска, неотрицательный - заголовок секции.
		ArrayList<long[]> items = new ArrayList<>(); // {смещение, индекс}
		ArrayList<String> categoryTitles = new ArrayList<>();
		ArrayList<String> boardNames = new ArrayList<>();
		ArrayList<String> boardTitles = new ArrayList<>();

		Matcher headerMatcher = SECTION_HEADER_PATTERN.matcher(html);
		while (headerMatcher.find()) {
			String title = cleanText(headerMatcher.group(1));
			if (title != null && !title.isEmpty()) {
				categoryTitles.add(title);
				items.add(new long[] {headerMatcher.start(), categoryTitles.size() - 1});
			}
		}
		Matcher boardMatcher = BOARD_LINK_PATTERN.matcher(html);
		while (boardMatcher.find()) {
			boardNames.add(boardMatcher.group(1));
			boardTitles.add(cleanText(boardMatcher.group(2)));
			items.add(new long[] {boardMatcher.start(), -boardNames.size()});
		}
		java.util.Collections.sort(items, (a, b) -> a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0);

		LinkedHashMap<String, ArrayList<Board>> categories = new LinkedHashMap<>();
		Set<String> usedBoardNames = new LinkedHashSet<>();
		String categoryTitle = null;
		for (long[] item: items) {
			if (item[1] >= 0) {
				categoryTitle = categoryTitles.get((int) item[1]);
				if (!categories.containsKey(categoryTitle)) {
					categories.put(categoryTitle, new ArrayList<>());
				}
			} else if (categoryTitle != null) {
				int index = (int) -item[1] - 1;
				String boardName = boardNames.get(index);
				// Одна и та же доска не должна попасть в две секции, если ссылка
				// на неё стоит на странице дважды
				if (usedBoardNames.add(boardName)) {
					categories.get(categoryTitle).add(new Board(boardName, boardTitles.get(index)));
				}
			}
		}

		ArrayList<BoardCategory> result = new ArrayList<>();
		for (Map.Entry<String, ArrayList<Board>> entry: categories.entrySet()) {
			if (!entry.getValue().isEmpty()) {
				result.add(new BoardCategory(entry.getKey(), entry.getValue()));
			}
		}
		if (result.isEmpty()) {
			// Без исключения Dashchan не отличит пустой список досок от ответа,
			// который вообще не удалось разобрать. У ParseException только конструктор
			// без аргументов или с Throwable - сообщения здесь не бывает.
			throw new ParseException();
		}
		return result;
	}

	private static String readFully(InputStream input) throws IOException {
		StringBuilder sb = new StringBuilder();
		BufferedReader reader = new BufferedReader(
				new InputStreamReader(input, StandardCharsets.UTF_8));
		char[] buffer = new char[8192];
		int length;
		while ((length = reader.read(buffer)) >= 0) {
			sb.append(buffer, 0, length);
		}
		return sb.toString();
	}

	/**
	 * <p>Превращает содержимое тега в название. Комментарии и теги снимаем до
	 * раскрытия сущностей: иначе {@code &mdash;} из закомментированной старой
	 * разметки превращается в тире и остаётся в середине названия, а счётчик
	 * тредов {@code [12345]} - в конец.</p>
	 */
	private static String cleanText(String text) {
		if (text == null) {
			return null;
		}
		text = HTML_COMMENT_PATTERN.matcher(text).replaceAll(" ");
		text = BOARD_COUNT_PATTERN.matcher(text).replaceAll(" ");
		text = HTML_TAG_PATTERN.matcher(text).replaceAll(" ");
		text = text.replace("&mdash;", "—").replace("&ndash;", "–")
				.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
				.replace("&lt;", "<").replace("&gt;", ">");
		text = WHITESPACE_PATTERN.matcher(text).replaceAll(" ").trim();
		int start = 0;
		int end = text.length();
		while (start < end && isDash(text.charAt(start))) {
			start++;
		}
		while (end > start && isDash(text.charAt(end - 1))) {
			end--;
		}
		return text.substring(start, end).trim();
	}

	private static boolean isDash(char ch) {
		return Character.isWhitespace(ch) || ch == '-' || ch == '—' || ch == '–';
	}
}
