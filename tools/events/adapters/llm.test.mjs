import { test } from 'node:test';
import assert from 'node:assert/strict';

import { buildRequest, costOf, crawl, eventsFromLlm, MAX_PAGE_CHARS, MODEL, OUTPUT_SCHEMA, pageText, parseResponse, PRICING } from './llm.mjs';

const HTML = `
  <html><head><title>Events | A park</title></head>
  <body><script>ignore me</script><h1>What's on</h1><p>Autumn Jam, Saturday 19 September 2026, 12–6pm.</p></body></html>
`;

test('pageText drops scripts and caps the length', () => {
  const text = pageText(HTML);
  assert.ok(!text.includes('ignore me'));
  assert.ok(text.includes('Autumn Jam'));
  assert.ok(pageText(`<p>${'x'.repeat(MAX_PAGE_CHARS * 2)}</p>`).length <= MAX_PAGE_CHARS);
});

test('the request is Haiku, temperature 0 and a strict JSON schema, per §18c', () => {
  const body = buildRequest({ html: HTML, url: 'https://example.invalid/events', today: '2026-09-08' });
  assert.equal(body.model, MODEL);
  assert.equal(body.temperature, 0);
  assert.equal(body.output_config.format.type, 'json_schema');
  assert.equal(body.output_config.format.schema, OUTPUT_SCHEMA);
  assert.equal(OUTPUT_SCHEMA.properties.events.items.additionalProperties, false);
  assert.ok(body.messages[0].content.includes('Today is 2026-09-08'));
  assert.ok(body.messages[0].content.includes('https://example.invalid/events'));
});

test('costOf prices a call from the response’s own usage', () => {
  const cost = costOf({ input_tokens: 1_000_000, output_tokens: 1_000_000 });
  assert.equal(cost, PRICING.inputPerMTok + PRICING.outputPerMTok);
  assert.equal(costOf(undefined), 0);
});

test('parseResponse returns null rather than throwing on rubbish', () => {
  assert.deepEqual(parseResponse({ content: [{ type: 'text', text: '{"events":[]}' }] }), { events: [] });
  assert.equal(parseResponse({ content: [{ type: 'text', text: 'not json' }] }), null);
  assert.equal(parseResponse({}), null);
});

test('model output goes through the same validator as every other adapter', () => {
  const payload = {
    events: [
      {
        title: 'Autumn Jam',
        start_date: '2026-09-19',
        end_date: null,
        start_time: '12:00',
        end_time: '18:00',
        location: 'A park',
        price: '£5',
        description: 'A jam.'
      },
      { title: '', start_date: '2026-09-19', end_date: null, start_time: null, end_time: null, location: null, price: null, description: null },
      { title: 'Made-up nonsense', start_date: 'whenever', end_date: null, start_time: null, end_time: null, location: null, price: null, description: null }
    ]
  };
  const { events, rejected } = eventsFromLlm(payload, {
    url: 'https://example.invalid/events',
    sourceId: 'example',
    today: '2026-09-08'
  });
  assert.equal(events.length, 1);
  assert.equal(rejected.length, 2);
  assert.equal(events[0].confidence, 'inferred');
  assert.deepEqual(events[0].price, { label: 'Entry', amount: '5', currency: 'GBP' });
});

test('an event the model dates into the past is dropped', () => {
  const { events } = eventsFromLlm(
    { events: [{ title: 'Last year’s jam', start_date: '2025-09-19', end_date: null, start_time: null, end_time: null, location: null, price: null, description: null }] },
    { url: 'https://example.invalid/e', sourceId: 'example', today: '2026-09-08' }
  );
  assert.deepEqual(events, []);
});

test('with no API key the adapter does nothing at all, and says so', async () => {
  let fetched = false;
  const result = await crawl(
    { id: 'example', config: { url: 'https://example.invalid/events' } },
    {
      env: {},
      today: '2026-09-08',
      fetch: async () => {
        fetched = true;
        return { body: HTML };
      }
    }
  );
  assert.deepEqual(result.events, []);
  assert.equal(fetched, false, 'no key means not even a page fetch');
  assert.match(result.notes[0], /ANTHROPIC_API_KEY not set/);
});

test('with a key, the adapter validates what comes back and logs the cost', async () => {
  const logged = [];
  const result = await crawl(
    { id: 'example', config: { url: 'https://example.invalid/events' } },
    {
      env: { ANTHROPIC_API_KEY: 'sk-ant-not-a-real-key' },
      today: '2026-09-08',
      log: (line) => logged.push(line),
      fetch: async () => ({ body: HTML }),
      fetchImpl: async (url, init) => {
        assert.equal(init.headers['x-api-key'], 'sk-ant-not-a-real-key');
        assert.equal(init.headers['anthropic-version'], '2023-06-01');
        return {
          ok: true,
          json: async () => ({
            content: [
              {
                type: 'text',
                text: JSON.stringify({
                  events: [
                    {
                      title: 'Autumn Jam',
                      start_date: '2026-09-19',
                      end_date: null,
                      start_time: '12:00',
                      end_time: '18:00',
                      location: 'A park',
                      price: 'Free',
                      description: 'A jam.'
                    }
                  ]
                })
              }
            ],
            usage: { input_tokens: 2000, output_tokens: 200 }
          })
        };
      }
    }
  );
  assert.equal(result.events.length, 1);
  assert.ok(logged.some((l) => l.includes('cost=$')));
  assert.ok(result.notes.some((n) => n.startsWith('extraction cost $')));
});

test('an API failure costs the source, not the run', async () => {
  const result = await crawl(
    { id: 'example', config: { url: 'https://example.invalid/events' } },
    {
      env: { ANTHROPIC_API_KEY: 'k' },
      today: '2026-09-08',
      fetch: async () => ({ body: HTML }),
      fetchImpl: async () => ({ ok: false, status: 529, text: async () => 'overloaded' })
    }
  );
  assert.deepEqual(result.events, []);
  assert.match(result.notes[0], /HTTP 529/);
});
