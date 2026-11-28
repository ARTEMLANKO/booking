"use strict";

const field = id => document.getElementById(id);
const route = location.pathname.slice(1);
const dialog = field("confirm");
const submit = field("submit");
const back = field("back");
const date = field("date");
const room = field("room");
const stateLabels = {
    FREE: "Свободен", BUSY: "Занят", MINE: "Моя бронь", UNAVAILABLE: "Недоступен",
    ACTIVE: "Действует", CANCELLED: "Отменено", COMPLETED: "Завершено"
};
let csrfToken;
let scheduleRequest;

class ApiError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}

async function api(url, options = {}) {
    let response;
    try {
        response = await fetch(url, options);
    } catch (error) {
        if (error.name === "AbortError") throw error;
        throw new ApiError(0, "Не удалось связаться с сервером. Повторите действие.");
    }
    if (response.status === 401) location.replace("/login");
    if (!response.ok) {
        const body = await response.json().catch(() => ({}));
        throw new ApiError(response.status, body.message ?? "Не удалось выполнить запрос. Повторите действие.");
    }
    return response.json();
}

function post(url, data) {
    const headers = {"X-CSRF-Token": csrfToken};
    if (data) headers["Content-Type"] = "application/json";
    return api(url, {method: "POST", headers, body: data && JSON.stringify(data)});
}

function notice(message, success = false) {
    const element = field("notice");
    element.hidden = !message;
    element.textContent = message;
    element.className = success ? "success" : "error";
}

const dayText = iso => iso.slice(0, 10).split("-").reverse().join(".");
const timeText = ({slotStart, slotEnd}) => slotStart.slice(11, 16) + "–" + slotEnd.slice(11, 16);

function badge(cell, state) {
    const element = document.createElement("span");
    element.className = "badge " + state;
    element.textContent = stateLabels[state];
    cell.append(element);
}

function action(cell, label, handler) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "secondary";
    button.textContent = label;
    button.onclick = handler;
    cell.append(button);
}

function confirm({title, detail, confirmLabel, backLabel, execute, refresh, result}) {
    field("confirm-title").textContent = title;
    field("confirm-detail").textContent = detail;
    back.textContent = backLabel;
    submit.textContent = confirmLabel;
    submit.onclick = async () => {
        submit.disabled = back.disabled = true;
        notice("");
        try {
            await execute();
            dialog.close();
            await refresh();
            notice(result, true);
        } catch (error) {
            if (error.status && !dialog.open) {
                notice(error.message);
                return;
            }
            if (error.status && error.status < 500) {
                dialog.close();
                try {
                    await refresh();
                    notice(error.status === 409 && route === "schedule"
                        ? error.message + " Расписание обновлено." : error.message);
                } catch {
                    notice(error.message + " Не удалось обновить данные.");
                }
            } else if (dialog.open) {
                field("confirm-detail").textContent = detail + " " + error.message;
            } else {
                notice(result + " " + error.message);
            }
        } finally {
            submit.disabled = back.disabled = false;
        }
    };
    dialog.showModal();
}

back.onclick = () => dialog.close();
dialog.addEventListener("cancel", event => {
    if (submit.disabled) event.preventDefault();
});

async function renderSchedule() {
    scheduleRequest?.abort();
    const request = new AbortController();
    scheduleRequest = request;
    const table = field("schedule-table");
    const empty = field("schedule-empty");
    table.hidden = true;
    empty.hidden = false;
    field("room-detail").textContent = "";
    if (!room.value || !date.value || !date.checkValidity()) {
        empty.textContent = room.value ? "Выберите дату в пределах 14 дней." : "Переговорные пока не добавлены.";
        return;
    }
    empty.textContent = "Загрузка расписания…";
    const params = new URLSearchParams({roomId: room.value, date: date.value});
    let schedule;
    try {
        schedule = await api("/api/schedule?" + params, {signal: request.signal});
    } catch (error) {
        if (request.signal.aborted) return;
        empty.hidden = true;
        throw error;
    }
    if (request.signal.aborted) return;
    field("room-detail").textContent = schedule.room.building + " · Вместимость " + schedule.room.capacity;
    empty.textContent = "В этот день переговорные недоступны.";
    empty.hidden = schedule.slots.length !== 0;
    table.hidden = !empty.hidden;
    const body = field("slots");
    body.replaceChildren();
    for (const slot of schedule.slots) {
        const row = body.insertRow();
        row.insertCell().textContent = timeText(slot);
        badge(row.insertCell(), slot.state);
        const cell = row.insertCell();
        if (slot.state === "FREE") {
            action(cell, "Выбрать", () => confirm({
                title: "Подтверждение бронирования",
                detail: [schedule.room.name, schedule.room.building, dayText(slot.slotStart), timeText(slot)].join(" · "),
                confirmLabel: "Забронировать", backLabel: "Назад",
                execute: () => post("/api/bookings", {roomId: schedule.room.id, slotStart: slot.slotStart}),
                refresh: renderSchedule, result: "Бронь создана."
            }));
        }
    }
}

async function renderBookings() {
    const bookings = await api("/api/bookings");
    const body = field("bookings");
    body.replaceChildren();
    field("bookings-empty").hidden = bookings.length !== 0;
    field("bookings-table").hidden = bookings.length === 0;
    for (const booking of bookings) {
        const row = body.insertRow();
        row.insertCell().textContent = booking.room.name + " · " + booking.room.building;
        row.insertCell().textContent = dayText(booking.slotStart);
        row.insertCell().textContent = timeText(booking);
        badge(row.insertCell(), booking.status);
        const cell = row.insertCell();
        if (booking.canCancel) {
            action(cell, "Отменить бронь", () => confirm({
                title: "Отменить бронирование?",
                detail: [booking.room.name, dayText(booking.slotStart), timeText(booking)].join(" · "),
                confirmLabel: "Отменить бронь", backLabel: "Оставить бронь",
                execute: () => post("/api/bookings/" + booking.id + "/cancel"),
                refresh: renderBookings, result: "Бронь отменена."
            }));
        }
    }
}

async function init() {
    if (!["login", "schedule", "my-bookings"].includes(route)) {
        location.replace("/");
        return;
    }
    if (route === "login") {
        field("login").hidden = false;
        field("login-error").hidden = !new URLSearchParams(location.search).has("error");
    }
    const session = await api("/api/session");
    csrfToken = session.csrfToken;
    document.querySelectorAll("[name=csrfToken]").forEach(input => input.value = csrfToken);
    if (route === "login") {
        if (session.authenticated) location.replace("/schedule");
        else field("login").querySelector("button").disabled = false;
        return;
    }
    if (!session.authenticated) {
        location.replace("/login");
        return;
    }
    field(route).hidden = false;
    field("navigation").hidden = false;
    document.querySelector('nav a[href="' + location.pathname + '"]').setAttribute("aria-current", "page");
    if (route === "my-bookings") {
        await renderBookings();
        return;
    }
    date.min = session.today;
    date.max = session.lastDate;
    date.value = session.today;
    const rooms = await api("/api/rooms");
    for (const item of rooms) room.add(new Option(item.name + " · " + item.building, item.id));
    for (const filter of [date, room]) {
        filter.onchange = () => {
            notice("");
            renderSchedule().catch(error => notice(error.message));
        };
    }
    await renderSchedule();
}

init().catch(error => notice(error.message));
