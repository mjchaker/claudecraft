// Duel test with a real player: challenge, fight back, win or lose, give up, and leave.
// Checks that nobody dies and that health and inventory survive. Expects a local server with
// ClaudeCraft installed and "Tester" opped. Set duel.claude-tactics to false in the server's
// config to run it without API credits, and duel.cooldown-seconds to 1.
const mineflayer = require('mineflayer');

const bot = mineflayer.createBot({
  host: process.env.MC_HOST || 'localhost',
  port: Number(process.env.MC_PORT || 25565),
  username: 'Tester',
  version: process.env.MC_VERSION || '26.4.1',
});

const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a);
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const lines = [];
let deaths = 0;
let failures = 0;
let lowest = 20;

bot.on('message', (m) => { lines.push(m.toString()); log('CHAT |', m.toString()); });
bot.on('death', () => { deaths++; });
bot.on('health', () => { lowest = Math.min(lowest, bot.health); });
bot.on('kicked', (r) => log('KICKED |', JSON.stringify(r)));
bot.on('error', (e) => log('ERROR |', e.message));

function check(name, ok, detail = '') {
  log(ok ? 'PASS |' : 'FAIL |', name, detail);
  if (!ok) failures++;
}

async function until(test, ms) {
  for (const end = Date.now() + ms; Date.now() < end; await wait(50)) {
    if (test()) return true;
  }
  return false;
}

const said = (regex, from) => lines.slice(from).some((l) => regex.test(l));
const opponent = () => Object.values(bot.entities)
  .find((e) => e !== bot.entity && /mannequin/i.test(e.name || '') && e.position.distanceTo(bot.entity.position) < 30);
const items = () => bot.inventory.items().map((i) => `${i.name}x${i.count}`).sort().join(',');

async function command(text) {
  const from = lines.length;
  bot.chat(text);
  await wait(500);
  return from;
}

/** Duels on a level. When fighting, swings at the bot whenever it is close. */
async function duel(level, fight) {
  lowest = bot.health;
  const from = await command(`/duel ${level}`);
  check(`${level}: duel starts`, said(/challenged me/, from));
  check(`${level}: opponent appears`, await until(() => opponent(), 3000));
  let lastSwing = 0;
  const over = await until(() => {
    const foe = opponent();
    if (fight && foe && foe.position.distanceTo(bot.entity.position) < 3 && Date.now() - lastSwing > 650) {
      bot.lookAt(foe.position.offset(0, 1.2, 0), true);
      bot.attack(foe);
      lastSwing = Date.now();
    }
    return said(/beat|draw|left the duel|over/, from);
  }, 45000);
  check(`${level}: duel ends`, over);
  await wait(1500);
  check(`${level}: opponent is gone`, !opponent());
  return from;
}

bot.once('spawn', async () => {
  await wait(3000);
  await command('/gamemode survival');
  await command('/difficulty normal');
  await command('/time set day');
  await command('/clear');
  await command('/give Tester minecraft:netherite_sword');
  await command('/give Tester minecraft:bread 5');
  await wait(500);
  const kit = items();

  let from = await command('/duel banana');
  check('bad level is explained', said(/easy, normal or hard/, from));

  from = await duel('hard', false);
  check('hard: standing still loses', said(/I beat Tester/, from));
  check('hard: hits really landed', lowest < 20, `lowest health ${lowest}`);
  check('hard: health is restored', bot.health === 20, `health ${bot.health}`);

  await wait(1500);
  await bot.equip(bot.inventory.items().find((i) => i.name === 'netherite_sword'), 'hand');
  from = await duel('easy', true);
  check('easy: fighting back wins', said(/Tester beat me/, from));

  await wait(1500);
  from = await command('/duel normal');
  await command('/duel stop');
  await wait(500);
  check('stop: counts as leaving', said(/left the duel/, from));
  check('stop: opponent is gone', !opponent());

  await command('/gamemode creative');
  await wait(1500);
  from = await command('/duel easy');
  check('creative is refused', said(/survival mode first/, from));

  check('nobody died', deaths === 0, `deaths ${deaths}`);
  check('inventory is unchanged', items() === kit, items());
  log(failures === 0 ? 'ALL PASSED' : `${failures} FAILED`);
  bot.quit();
  process.exit(failures === 0 ? 0 : 1);
});
