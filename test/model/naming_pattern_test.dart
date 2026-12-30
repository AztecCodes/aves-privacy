import 'package:aves/locale/intl.dart';
import 'package:aves/model/naming_pattern.dart';
import 'package:intl/date_symbol_data_local.dart';
import 'package:test/test.dart';

import '../fake/media_store_service.dart';

void main() {
  setUpAll(() async {
    await initializeDateFormatting();
  });

  test('mixed processors', () {
    const entryCount = 42;
    final dateFormatLocale = IntlUtils.rootLocaleName;
    expect(
      NamingPattern.from(
        userPattern: 'pure literal',
        entryCount: entryCount,
        localeBcp47: dateFormatLocale,
      ).processors,
      [
        const LiteralNamingProcessor('pure literal'),
      ],
    );
    expect(
      NamingPattern.from(
        userPattern: 'prefix<date,yyyy-MM-ddTHH:mm:ss>suffix',
        entryCount: entryCount,
        localeBcp47: dateFormatLocale,
      ).processors,
      [
        const LiteralNamingProcessor('prefix'),
        DateNamingProcessor('yyyy-MM-ddTHH:mm:ss', dateFormatLocale),
        const LiteralNamingProcessor('suffix'),
      ],
    );
    expect(
      NamingPattern.from(
        userPattern: '<date,yyyy-MM-ddTHH:mm:ss> <name>',
        entryCount: entryCount,
        localeBcp47: dateFormatLocale,
      ).processors,
      [
        DateNamingProcessor('yyyy-MM-ddTHH:mm:ss', dateFormatLocale),
        const LiteralNamingProcessor(' '),
        const NameNamingProcessor(),
      ],
    );
  });

  test('random name', () async {
    NamingPattern from(String userPattern) => NamingPattern.from(
      userPattern: userPattern,
      entryCount: 2,
      localeBcp47: IntlUtils.rootLocaleName,
    );
    final processor = from(NamingPattern.defaultPatternFor(RandomNamingProcessor.key)).processors.single;
    final entry = FakeMediaStoreService.newImage('album', 'name');
    final name = processor.process(entry, 0, {});
    expect(name, matches(RegExp(r'^[0-9a-f]{16}$')));
    // stable for a given item, so that the preview matches the result
    expect(processor.process(entry, 0, {}), name);
    // different for other items and other operations
    expect(processor.process(entry, 1, {}), isNot(name));
    expect(from('<random>').processors.single.process(entry, 0, {}), isNot(name));
  });

  test('insertion offset', () {
    const userPattern = '<date,yyyy-MM-ddTHH:mm:ss> infix <name>';
    expect(NamingPattern.getInsertionOffset(userPattern, -1), 0);
    expect(NamingPattern.getInsertionOffset(userPattern, 1234), userPattern.length);
    expect(NamingPattern.getInsertionOffset(userPattern, 4), 26);
    expect(NamingPattern.getInsertionOffset(userPattern, 30), 30);
  });
}
