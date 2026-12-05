'use strict';
/*
 * Example N3xChat bot: @echobot
 *
 * Easiest run (BotFather flow):
 *   1. In the N3xChat app, open "N3x BotFather" and send /newbot.
 *   2. Copy the token it gives you.
 *   3. Run:  N3XBOT_TOKEN=n3xbot1_... node bots/example-bot.js
 *
 * Self-serve run (no BotFather needed):
 *   node bots/example-bot.js
 *   (generates ./echobot-key.json on first run and registers @echobot
 *    on the hosted N3xChat server; set N3XCHAT_RELAY to self-host)
 */
const { Bot } = require('./bot-api');

const bot = process.env.N3XBOT_TOKEN
  ? new Bot({
      token: process.env.N3XBOT_TOKEN,
      displayName: 'Echo Bot',
      commands: [
        { command: 'ping', description: 'Replies with pong' },
        { command: 'help', description: 'Shows help' },
        { command: 'buttons', description: 'Shows a demo with buttons' },
      ],
    })
  : new Bot({
      relayUrl: process.env.N3XCHAT_RELAY || undefined, // undefined = hosted default in bot-api.js
      username: 'echobot',
      displayName: 'Echo Bot',
      keyFile: './echobot-key.json',
      commands: [
        { command: 'ping', description: 'Replies with pong' },
        { command: 'help', description: 'Shows help' },
        { command: 'buttons', description: 'Shows a demo with buttons' },
      ],
    });

bot.command('ping', async (ctx) => { await ctx.reply('pong 🏓'); });
bot.command('help', async (ctx) => {
  await ctx.reply('I am @echobot. Send me anything and I echo it. Commands: /ping, /help, /buttons');
});
bot.command('buttons', async (ctx) => {
  await ctx.reply('Pick one:', {
    buttons: [
      { label: 'Red 🔴', data: 'color:red' },
      { label: 'Blue 🔵', data: 'color:blue' },
    ],
  });
});
bot.onCallback(async (ctx) => {
  await ctx.reply(`You tapped: ${ctx.data}`);
});
bot.onGroupInvite(async (ctx) => {
  console.log(`Joined group "${ctx.groupName}" (${ctx.groupId})`);
});
bot.onMessage(async (ctx) => {
  if (ctx.kind === 'sticker') {
    await ctx.replySticker(ctx.text);
    return;
  }
  await ctx.reply(`Echo: ${ctx.text}`);
});

(async () => {
  await bot.register();
  console.log(`@${bot.username} running (keyHash ${bot.keyHash}) via ${bot.relayUrl}`);
  bot.start(5000);
})();
