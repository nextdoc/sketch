// Run with Node 24: node --test examples/mobile_weather_app/happy_path_test.mts
// Compare with happy_path_test.clj. The functions pass the message payloads
// directly; Sketch supplies the routing, Malli validation and diagram in Clojure.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { test } from 'node:test';

type User = {
  userId: string;
  userName: string;
  status?: 'active' | 'blocked';
  latitude?: number;
  longitude?: number;
};

type City = {
  id: string;
  name: string;
  temp: number;
  feelsLike: number;
  alerts?: string[];
};

type UserRequest = { type: 'user-info'; userName: string };
type WeatherRequest = { userName: string; latitude: number; longitude: number };
type OneCall = { appId: string; lat: number; lon: number };

function store() {
  return { userProfiles: new Map<string, User>(), cities: new Map<string, City>() };
}

function initialFixtures() {
  return {
    iphone: { userName: 'Rich', lat: -33.890897, long: 151.276801 },
    sydney: {
      lat: -33.890897, lon: 151.276801, timezone: 'Australia/Sydney', timezoneOffset: 36000,
      current: {
        dt: 1684929490, sunrise: 1684926645, sunset: 1684977332,
        temp: 295.15, feelsLike: 295.87, pressure: 1012, humidity: 72,
        dewPoint: 289.82, uvi: 5.2, clouds: 20, visibility: 10000,
        windSpeed: 5.7, windDeg: 135, windGust: 8.2,
        weather: [{ id: 800, main: 'Clear', description: 'clear sky', icon: '01d' }],
      },
    },
  };
}

test('happy path: a new user gets the current weather and then a storm alert', () => {
  // reset-system! — Core Data is private to the phone. Lambda and the SQS
  // worker share DynamoDB, not the phone's copy of a record.
  const { iphone, sydney } = initialFixtures();
  const coreData = store();
  const ddb = store();
  const env = new Map<string, string>();

  function appUserInfoRequest(): UserRequest {
    assert.equal(coreData.userProfiles.size, 0);
    assert.equal(coreData.cities.size, 0);
    const user = { userId: randomUUID(), userName: iphone.userName };
    coreData.userProfiles.set(user.userId, user);
    return { type: 'user-info', userName: user.userName };
  }

  function lambdaColdStart() {
    env.set('API_KEY', 'example-key');
  }

  function apiUserInfoResponse({ userName }: UserRequest): User {
    const matches = [...ddb.userProfiles.values()].filter(user => user.userName === userName);
    assert.equal(matches.length, 0); // The new-user case in weather_domain.cljc.
    const user: User = { userId: randomUUID(), userName, status: 'active' };
    ddb.userProfiles.set(user.userId, user);
    return user;
  }

  function appHandleUserResponse(user: User): WeatherRequest {
    const [temporary] = coreData.userProfiles.values();
    assert.ok(temporary);
    assert.notEqual(temporary.userId, user.userId);
    coreData.userProfiles.delete(temporary.userId);
    coreData.userProfiles.set(user.userId, user);
    return { userName: user.userName, latitude: iphone.lat, longitude: iphone.long };
  }

  function oneCall(lat: number, lon: number): OneCall {
    const appId = env.get('API_KEY');
    assert.ok(appId);
    return { appId, lat, lon };
  }

  function lambdaWeatherStart({ userName, latitude, longitude }: WeatherRequest) {
    const matches = [...ddb.userProfiles.values()].filter(user => user.userName === userName);
    assert.equal(matches.length, 1);
    const [user] = matches;
    assert.ok(user);
    ddb.userProfiles.set(user.userId, { ...user, latitude, longitude });
    return oneCall(latitude, longitude);
  }

  function apiWeatherResponse({ lat, lon }: OneCall) {
    assert.equal(lat, sydney.lat);
    assert.equal(lon, sydney.lon);
    return sydney;
  }

  function lambdaWeatherResponse({ timezone, current }: typeof sydney): City {
    const city = { id: randomUUID(), name: timezone, temp: current.temp, feelsLike: current.feelsLike };
    ddb.cities.set(city.id, city);
    return city;
  }

  function appWeatherResponse(city: City) {
    coreData.cities.set(city.id, city);
  }

  function lambdaPollWeather() {
    const requests: OneCall[] = [];
    for (const { latitude, longitude } of ddb.userProfiles.values()) {
      if (latitude !== undefined && longitude !== undefined) requests.push(oneCall(latitude, longitude));
    }
    return requests;
  }

  function apiWeatherAlertResponse(request: OneCall) {
    return {
      ...apiWeatherResponse(request),
      alerts: [{
        senderName: 'Bureau of Meteorology',
        event: 'Severe Thunderstorm Warning',
        start: 1684929490, end: 1684977332,
        description: 'Severe thunderstorms likely to produce damaging winds and heavy rainfall',
        tags: ['Thunderstorm', 'Rain', 'Wind'],
      }],
    };
  }

  function lambdaPushWeatherAlert({ timezone, alerts }: ReturnType<typeof apiWeatherAlertResponse>) {
    const city = [...ddb.cities.values()].find(c => c.name === timezone);
    assert.ok(city);
    const withAlerts = { ...city, alerts: alerts.map(alert => alert.description) };
    ddb.cities.set(city.id, withAlerts);
    return {
      weatherChange: withAlerts,
      processAlert: { cityName: timezone, alertCount: alerts.length },
    };
  }

  function sqsProcessAlert({ cityName, alertCount }: { cityName: string; alertCount: number }) {
    const city = [...ddb.cities.values()].find(c => c.name === cityName);
    assert.equal(city?.alerts?.length, alertCount);
    assert.equal(ddb.userProfiles.size, 1); // A second actor reads the shared store (#8).
  }

  function appWeatherChange(updated: City) {
    const city = [...coreData.cities.values()].find(c => c.name === updated.name);
    if (city) coreData.cities.set(city.id, updated);
  }

  // app-start-chapter: request/response, then polling and two independent events.
  const request = appUserInfoRequest();
  lambdaColdStart();
  const user = apiUserInfoResponse(request);
  const location = appHandleUserResponse(user);
  assert.deepEqual([...coreData.userProfiles.values()], [user]);
  assert.equal(user.status, 'active');

  const initial = lambdaWeatherStart(location);
  const city = lambdaWeatherResponse(apiWeatherResponse(initial));
  appWeatherResponse(city);
  assert.equal(coreData.cities.get(city.id)?.temp, 295.15);

  const polls = lambdaPollWeather();
  assert.deepEqual(polls, [initial]);
  const [poll] = polls;
  assert.ok(poll);
  const events = lambdaPushWeatherAlert(apiWeatherAlertResponse(poll));
  assert.deepEqual(events.processAlert, { cityName: 'Australia/Sydney', alertCount: 1 });
  sqsProcessAlert(events.processAlert);
  assert.equal(coreData.cities.get(city.id)?.alerts, undefined);
  appWeatherChange(events.weatherChange);
  assert.deepEqual([...coreData.cities.values()], [...ddb.cities.values()]);
  assert.deepEqual(coreData.cities.get(city.id)?.alerts, [
    'Severe thunderstorms likely to produce damaging winds and heavy rainfall',
  ]);
});
