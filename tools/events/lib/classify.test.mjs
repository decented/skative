import { test } from 'node:test';
import assert from 'node:assert/strict';

import { TOPICS, TYPES, agesIn, classificationText, classifyAudiences, classifyFundedBy, classifySports, classifyTopic, classifyType, classifyWeather, exclusiveAudiencesIn, isOutdoorSpot } from './classify.mjs';

test('classifySports reads the source’s own words', () => {
  assert.deepEqual(classifySports('Skateboard Only Night'), ['skate']);
  assert.deepEqual(classifySports('SCOOTER JAM: U13, 13+ and PRO'), ['scooter']);
  assert.deepEqual(classifySports('BMX Coaching'), ['bmx']);
  assert.deepEqual(classifySports('Scooter and BMX jam'), ['scooter', 'bmx']);
});

test('classifySports gives all three for "all wheels", per §18c', () => {
  assert.deepEqual(classifySports('All wheels welcome'), ['skate', 'scooter', 'bmx']);
  assert.deepEqual(classifySports('all-wheels session'), ['skate', 'scooter', 'bmx']);
  assert.deepEqual(classifySports('Open Session'), ['skate', 'scooter', 'bmx']);
});

test('classifySports says nothing when the text says nothing', () => {
  assert.deepEqual(classifySports('Halloween All-Nighter'), []);
  assert.deepEqual(classifySports(''), []);
  assert.deepEqual(classifySports(null), []);
});

test('classifyType maps §18c’s keyword table', () => {
  assert.equal(classifyType('Autumn Comp Night'), 'comp');
  assert.equal(classifyType('National Championships finals'), 'comp');
  assert.equal(classifyType('ScootJam UK 2026'), 'jam');
  assert.equal(classifyType('Spanner Meet n Greet'), 'demo');
  assert.equal(classifyType('Learn to skate: beginners lessons'), 'lesson');
  assert.equal(classifyType('BMX Coaching'), 'lesson');
  assert.equal(classifyType('Girls Night'), 'session');
  assert.equal(classifyType('Skatepark opening'), null);
});

test('classifyType prefers the word that names the event over the word that names when', () => {
  assert.equal(classifyType('Competition Night'), 'comp');
  assert.equal(classifyType('Jam night'), 'jam');
});

test('classifyType does not read a school holiday as a lesson', () => {
  // Adrenaline Alley's events say things like "every school holiday"; a bare
  // "school" would make every one of them a lesson.
  assert.equal(classifyType('Golden Ticket Day — on during the school holiday'), null);
  assert.equal(classifyType('Sunday Skate School (Ages 5+)'), 'lesson');
  assert.equal(classifyType('Holiday camp, all week'), 'lesson');
});

test('classifyType does not read "open" or "series" as a competition', () => {
  assert.equal(classifyType('Open Session'), 'session');
  assert.equal(classifyType('Summer Series'), null);
});

test('a tour stop is a demo, not a session', () => {
  assert.equal(classifyType('Spanner Big Summer Tour'), 'demo');
  assert.equal(classifyType('UK tour stop'), 'demo');
  assert.equal(classifyType('Video premiere'), 'demo');
  assert.equal(classifyType('Board signing with the team'), 'demo');
});

test('an age cap means kids and an age floor means adults — and only that way round', () => {
  // A cap shuts adults out; a floor shuts children out, but only once it is
  // high enough to mean it. "Ages 5+" excludes nobody who can stand on a
  // board, so it names no audience at all.
  assert.deepEqual([...agesIn('Under 12')], ['kids']);
  assert.deepEqual([...agesIn('5 & Under')], ['kids']);
  assert.deepEqual([...agesIn('U13 heat')], ['kids']);
  assert.deepEqual([...agesIn('10 and younger')], ['kids']);
  assert.deepEqual([...agesIn('16+')], ['adults']);
  assert.deepEqual([...agesIn('over 18')], ['adults']);
  assert.deepEqual([...agesIn('Ages 5+')], []);
  assert.deepEqual([...agesIn('13+')], []);
  assert.deepEqual([...agesIn('no ages here')], []);
});

test('a stated age range is kids once its upper end is under 18, whatever KID_MAX_AGE would say alone', () => {
  // Flo Skatepark's real session name (§18f, the browser adapter).
  assert.deepEqual([...agesIn('5 to 17 Skateboarding Only')], ['kids']);
  assert.deepEqual([...agesIn('6-16 session')], ['kids']);
  // A range whose top end is an adult, or that runs backwards, names nobody.
  assert.deepEqual([...agesIn('18 to 30 session')], []);
  assert.deepEqual([...agesIn('doors 9 to 5')], []);
});

test('the real Bookwhen titles classify by age', () => {
  assert.deepEqual(classifyAudiences('Little Wheels Club: Little Wheels, Big Fun! (5 & Under)'), ['kids']);
  assert.deepEqual(classifyAudiences('Shrednesday (Skateboard Only 16+)'), ['adults']);
  assert.deepEqual(classifyAudiences('Sunday Service- Skateboards Only 16+'), ['adults']);
  assert.deepEqual(classifyAudiences('Skatepark Mixed Session (Ages 5+)'), []);
});

test('the title decides, and a body’s heat categories do not', () => {
  // Adrenaline Alley's anniversary jam lists "U13, 13+, and PRO" — heats, not
  // an audience. Reading them put `kids` on an event open to everyone.
  assert.deepEqual(
    classifyAudiences(
      '24TH ANNIVERSARY EVENT – RIDER PASS',
      'SCOOTER JAM: U13, 13+, and PRO. BMX JAM: U10, U13, 13+, and PRO. SKATEBOARD JAM: All ages welcome.'
    ),
    []
  );
  assert.deepEqual(
    classifyAudiences('SCOOTJAM UK 2026 – INVITE ONLY', 'Youth Elite Championships for younger age groups; the next generation.'),
    []
  );
  // A supervision rule names both kids and adults and means neither.
  assert.deepEqual(
    classifyAudiences('SPECTATOR – HALLOWEEN ALL-NIGHTER 2026', 'RIDERS AGE 12 & UNDER SHOULD BE ACCOMPANIED BY AN ADULT.'),
    []
  );
});

test('a body counts only when it says "only"', () => {
  assert.deepEqual([...exclusiveAudiencesIn('This one is women only.')], ['women']);
  assert.deepEqual([...exclusiveAudiencesIn('Only for juniors this week.')], ['kids']);
  assert.deepEqual([...exclusiveAudiencesIn('A girls-only night.')], ['women']);
  assert.deepEqual([...exclusiveAudiencesIn('Plenty of kids come along.')], []);
  assert.deepEqual([...exclusiveAudiencesIn('Only 25 places.')], []);
  assert.deepEqual(classifyAudiences('Open session', 'Ladies only, please.'), ['women']);
});

test('classifyAudiences reads §18a’s closed vocabulary', () => {
  assert.deepEqual(classifyAudiences('Beginners Night'), ['beginners']);
  assert.deepEqual(classifyAudiences('Girls & LGBTQ+ Only Night'), ['women']);
  assert.deepEqual(classifyAudiences('Over 30s session, adults only'), ['adults']);
  assert.deepEqual(classifyAudiences('Little Wheels Club (5 & Under) for kids'), ['kids']);
  assert.deepEqual(classifyAudiences('Learn to ride — women and girls'), ['beginners', 'women']);
});

test('classifyAudiences never invents "mixed"', () => {
  assert.deepEqual(classifyAudiences('Autumn Jam'), []);
  assert.deepEqual(classifyAudiences(''), []);
});

test('classificationText joins with a separator a phrase cannot span', () => {
  const text = classificationText({ title: 'Learn', location: 'The Park', description: 'to ride here' });
  assert.equal(text, 'Learn | The Park | to ride here');
  // "learn to" is a phrase in the beginners table; split across two fields it
  // must not match, or a title's last word could pair with a description's
  // first to invent an audience neither field claimed.
  assert.deepEqual(classifyAudiences(text), []);
});

// ---------------------------------------------------------------- §21b: weather

test('classifyWeather reads the source’s own words for an outdoor, weather-dependent session', () => {
  assert.equal(classifyWeather('Outdoor coaching, weather permitting'), 'dependent');
  assert.equal(classifyWeather('Weather dependent — may be cancelled at short notice'), 'dependent');
  assert.equal(classifyWeather('An open-air jam in the car park'), 'dependent');
  assert.equal(classifyWeather('Indoor skatepark, open every day'), null, '"open every day" is not "open-air"');
  assert.equal(classifyWeather('Beginners Night'), null);
  assert.equal(classifyWeather(''), null);
});

test('isOutdoorSpot reads the catalogue’s own kind and indoor fields', () => {
  assert.equal(isOutdoorSpot({ kind: 'park', indoor: false }), true);
  assert.equal(isOutdoorSpot({ kind: 'street' }), true, 'indoor absent reads as not indoor');
  assert.equal(isOutdoorSpot({ kind: 'bowl', indoor: false }), true);
  assert.equal(isOutdoorSpot({ kind: 'pump-track' }), true);
  assert.equal(isOutdoorSpot({ kind: 'diy' }), true);
  // `kind: 'indoor'` and an outdoor-shaped kind whose own `indoor` flag says
  // otherwise both read as not outdoor — the boolean is the finer signal.
  assert.equal(isOutdoorSpot({ kind: 'indoor' }), false);
  assert.equal(isOutdoorSpot({ kind: 'park', indoor: true }), false, 'an indoor facility catalogued under an outdoor-shaped kind');
  assert.equal(isOutdoorSpot({ kind: 'shop' }), false);
  assert.equal(isOutdoorSpot(null), false);
});

// ---- workshops (decisions v0.2 §22) ----------------------------------------

test('workshop is the sixth type, and riding tuition is still a lesson', () => {
  // Read most-specific first, so `workshop` sits above `lesson`: the words
  // overlap and the more specific reading has to win.
  assert.deepEqual(TYPES, ['comp', 'jam', 'demo', 'workshop', 'lesson', 'session']);
  assert.equal(classifyType('Deck painting workshop'), 'workshop');
  assert.equal(classifyType('Judging masterclass'), 'workshop');
  assert.equal(classifyType('How to become a coach'), 'workshop');
  // The line §22 draws: whether anybody gets on a board to learn the thing.
  assert.equal(classifyType('Beginners Skateboarding Course'), 'lesson');
  assert.equal(classifyType('Learn to skate lessons'), 'lesson');
  assert.equal(classifyType('Bowl jam'), 'jam');
});

test('a taught thing with a non-riding topic is a workshop whatever it is called', () => {
  // §22's "course" and "taster day when not riding", without moving 'course'
  // into the workshop list and turning every riding course into one.
  assert.equal(classifyType('Skatepark design taster day'), 'workshop');
  assert.equal(classifyType('Get Rolling coaching course'), 'workshop');
  assert.equal(classifyType('Screen printing day'), 'workshop');
  assert.equal(classifyType('Saturday skateboarding course'), 'lesson');
});

test('an inclusion session is riding, not a workshop, whatever taught word it carries', () => {
  // TAUGHT_WORDS holds "session" and "club" for the non-riding topics that
  // really are taught in one ("Screen printing day", "STEM session"), but
  // `inclusion` names *who* a session is for, not a thing being taught: it is
  // still riding, done alongside the disabled community. "Adaptive
  // skateboarding session" was coming out as a workshop before this override
  // excluded the topic entirely.
  assert.equal(classifyType('Adaptive skateboarding session'), 'session');
  assert.equal(classifyType('SEND skate club'), 'session');
  // "programme" is a taught word but not itself a table word for any type —
  // the point stands even where it leaves the event with no type at all
  // rather than inventing one, same as any other silent page.
  assert.equal(classifyType('Disability access programme, every Tuesday'), null);
});

test('a beginners’ coaching course is a lesson, not a workshop', () => {
  // "coaching course" is in §22's `coaching` topic list because that is also
  // Skateboard GB's own name for its coach-award programme — but it is also
  // what an ordinary riding course calls itself, and the override used to
  // read the phrase alone as enough to make it a workshop. Only an explicit
  // coach-*education* phrase does that now; a bare "coaching course" falls
  // through to the keyword table and lands on `lesson`, same as any other
  // riding course.
  assert.equal(classifyType('Beginners coaching course, all levels welcome'), 'lesson');
  assert.equal(classifyType('ABC Skateboarding: Saturday coaching course for kids'), 'lesson');
});

test('only an explicit coach-education phrase makes a coaching course a workshop', () => {
  // The genuine article: Skateboard GB's own coach-award course, and the
  // other phrases that could only describe training someone to *coach*, not
  // to ride.
  assert.equal(classifyType('Get Rolling coaching course'), 'workshop');
  assert.equal(classifyType('How to become a coach: a training day for volunteers'), 'workshop');
  assert.equal(classifyType('Coaching award training day'), 'workshop');
  assert.equal(classifyType('Coach education programme'), 'workshop');
});

test('classifyTopic reads §22’s seven, in the vocabulary’s order', () => {
  assert.deepEqual(TOPICS, ['engineering', 'build', 'art', 'design', 'coaching', 'officiating', 'inclusion']);
  assert.equal(classifyTopic('Skateboards to Starships STEM day'), 'engineering');
  assert.equal(classifyTopic('Build your own board'), 'build');
  assert.equal(classifyTopic('Deck painting afternoon'), 'art');
  assert.equal(classifyTopic('Skatepark design consultation'), 'design');
  assert.equal(classifyTopic('Further Coaching Skills'), 'coaching');
  assert.equal(classifyTopic('Judge training'), 'officiating');
  assert.equal(classifyTopic('Adaptive skateboarding session'), 'inclusion');
});

test('an uncertain topic is left absent rather than guessed', () => {
  // §22 is explicit about this, and it is the whole reason the app can treat
  // a topic chip as a promise about what it selects.
  assert.equal(classifyTopic('Beginners Night'), null);
  assert.equal(classifyTopic('Bowl jam'), null);
  assert.equal(classifyTopic(''), null);
  assert.equal(classifyTopic(null), null);
});

test('classifyFundedBy names the body that paid, from either word', () => {
  assert.equal(classifyFundedBy('Funded by Sport England'), 'Sport England');
  assert.equal(classifyFundedBy('supported by Hertfordshire County Council.'), 'Hertfordshire County Council');
  assert.equal(classifyFundedBy('A free session, sponsored by UKSPF, all welcome'), 'UKSPF');
});

test('classifyFundedBy refuses a sentence that is not a name', () => {
  // "Free · funded by everyone who came last year" is not a line to put on a
  // card: a funder is a named body, so it has a proper noun in it.
  assert.equal(classifyFundedBy('funded by the generosity of everyone who came last year'), null);
  assert.equal(classifyFundedBy('funded by our members'), null);
  assert.equal(classifyFundedBy('Beginners Night'), null);
  assert.equal(classifyFundedBy(''), null);
  // "donations from people who skate here" names nobody, however true it is.
  assert.equal(classifyFundedBy('funded by donations from people who skate here'), null);
});

test('classifyFundedBy requires a name-shaped clause, not just a capital letter somewhere in the sentence', () => {
  // A single stray proper noun in an otherwise ordinary sentence used to be
  // enough — a park saying "funded by Sport England and generous local
  // businesses who came forward this year" would tag the whole clause. A
  // funder's name is 1-5 words, or one of the funders whose own materials do
  // not always capitalise it.
  assert.equal(classifyFundedBy('funded by Sport England and generous local businesses who came forward this year'), null);
  assert.equal(classifyFundedBy('funded by ukspf'), 'ukspf');
  assert.equal(classifyFundedBy('Funded by London Borough of Hackney'), 'London Borough of Hackney');
  assert.equal(classifyFundedBy('Supported by Skateboard GB and Sport England'), 'Skateboard GB and Sport England');
});

test('classifyFundedBy strips HTML markup and control characters before a name ever reaches the tag', () => {
  // JSON-LD `description` fields routinely carry a venue's own markup —
  // without this, "funded by <strong>Sport England</strong>" was putting the
  // tags themselves on the card.
  assert.equal(classifyFundedBy('funded by <strong>Sport England</strong>'), 'Sport England');
  assert.equal(classifyFundedBy('<p>Session details. Funded by Sport England.</p>'), 'Sport England');
  // A control character inside the funder's own clause is scrubbed rather
  // than breaking the name-shape check on the words either side of it.
  assert.equal(classifyFundedBy('Funded by Sport\u0007 England'), 'Sport England');
});
