package io.gameharness.survival;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The local vocabulary also works when a model is unavailable. */
record ChatIntent(Action action, PlayerTasks.Job job, int count, boolean stopAfter) {
    enum Action { HELLO, THANKS, STATUS, HELP, CANCEL, ASSIGN }
    private static final Pattern COURTESY = Pattern.compile(
        "^(?:(?:привет|пожалуйста|помоги мне|помоги|можешь|сейчас|hi|hello|please|can you|could you|help me) +)+");
    private static final Pattern VERB = Pattern.compile(
        "^(?:сруб(?:и|ить)|наруб(?:и|ить)|соб(?:ери|рать)|доб(?:удь|ыть)|накопай|скрафти(?:ть)?|сдела(?:й|ть)|постро(?:й|ить)|"
        + "chop(?: down)?|cut down|gather|collect|mine|craft|make|build|get|enter) +");
    private static final Pattern THEN = Pattern.compile(" +(?:(?:а |и |and )?(?:потом|затем|после этого|then|afterwards) +|(?:and |и )(?=stop|остановись))");
    private static final Pattern NUMBER = Pattern.compile("(?U)\\b[0-9]+\\b");

    static ChatIntent parse(String text) {
        String n = text.toLowerCase(Locale.ROOT).replace('ё','е').replace('_',' ')
            .replaceAll("[,.;:!?]+", " ").strip().replaceAll("\\s+", " ");
        if (n.matches("привет(?:ик)?|здравствуй|hello|hi|hey")) return simple(Action.HELLO);
        if (n.matches("спасибо(?: большое)?|thanks|thank you")) return simple(Action.THANKS);
        if (n.matches("помощь|что ты умеешь|команды|help|what can you do")) return simple(Action.HELP);
        if (n.matches("статус|что (?:ты )?делаешь|какая (?:у тебя )?цель|status|what are you doing|what is your goal"))
            return simple(Action.STATUS);
        if (n.matches("отмени(?: (?:задание|просьбу))?|вернись к прошлой задаче|cancel(?: (?:this )?(?:task|request))?"))
            return simple(Action.CANCEL);
        String[] parts = THEN.split(COURTESY.matcher(n).replaceFirst(""), 2);
        boolean stop = false;
        if (parts.length == 2) {
            if (parts[1].matches("(?:остановись|остановиться|стоп|stop)(?: пожалуйста| please)?")) stop = true;
            else if (!parts[1].matches("(?:возвращайся|вернись|продолжай|вернуться|resume|continue|return|go back)(?: .*)?")) return null;
        }
        Matcher verb = VERB.matcher(parts[0]);
        if (!verb.find()) return null;
        String subject = parts[0].substring(verb.end()).replaceAll(" (?:сейчас|пожалуйста|please|now)$","").strip();
        Matcher quantity = NUMBER.matcher(subject);
        int amount = 0;
        if (quantity.find()) {
            try { amount = Integer.parseInt(quantity.group()); } catch (NumberFormatException e) { return null; }
            if (amount < 1 || amount > 64 || quantity.find()) return null;
            subject = NUMBER.matcher(subject).replaceAll("").strip();
        }
        subject = subject.replaceFirst("^(?:a |an |some |the |мне |немного )","").strip();
        PlayerTasks.Job job;
        if (subject.matches("дерев(?:о|а|ья|ьев)|древесин[уаы]|бревн(?:а|о)?|бревен|trees?|wood|logs?")) job = PlayerTasks.Job.LOGS;
        else if (subject.matches("кам(?:ень|ня|ни)|булыжник(?:а|ов|и)?|cobblestone|stone")) job = PlayerTasks.Job.STONE;
        else if (subject.matches("алмаз(?:ы|ов)?|diamonds?")) job = PlayerTasks.Job.DIAMOND;
        else if (subject.matches("(?:a )?(?:nether )?portal|the nether|nether|портал(?: в (?:незер|ад))?")) job = PlayerTasks.Job.NETHER_PORTAL;
        else if (subject.matches("wooden pickaxe|деревянн(?:ую|ая) кирк[уа]")) job = PlayerTasks.Job.WOODEN_PICKAXE;
        else if (subject.matches("stone pickaxe|каменн(?:ую|ая) кирк[уа]")) job = PlayerTasks.Job.STONE_PICKAXE;
        else if (subject.matches("iron pickaxe|железн(?:ую|ая) кирк[уа]")) job = PlayerTasks.Job.IRON_PICKAXE;
        else if (subject.matches("diamond pickaxe|алмазн(?:ую|ая) кирк[уа]")) job = PlayerTasks.Job.DIAMOND_PICKAXE;
        else return null;
        if (!job.counted() && amount > 1) return null;
        if (amount == 0) amount = job == PlayerTasks.Job.LOGS ? 4 : job == PlayerTasks.Job.STONE ? 8 : 1;
        return new ChatIntent(Action.ASSIGN, job, amount, stop);
    }

    private static ChatIntent simple(Action action) { return new ChatIntent(action, null, 0, false); }
}
